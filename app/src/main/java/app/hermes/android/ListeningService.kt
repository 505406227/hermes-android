package app.hermes.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.ByteString
import java.io.File
import java.util.Locale
import java.util.UUID

internal const val SERVER_TTS_MAX_TEXT_CHARS = 2_000
internal const val SERVER_TTS_MAX_AUDIO_BYTES = 10L * 1024L * 1024L
private const val SERVER_TTS_CACHE_SUBDIR = "listening_tts"
private val SERVER_TTS_ALLOWED_EXTENSIONS = setOf("mp3", "mpeg", "wav", "ogg", "m4a", "mp4", "aac", "webm")

internal sealed interface ServerTtsAudioResult {
    data class AudioBytes(
        val bytes: ByteArray,
        val extension: String = "mp3",
    ) : ServerTtsAudioResult

    data class Failed(
        val reason: String,
    ) : ServerTtsAudioResult
}

internal typealias ServerTtsSynthesizer = suspend (ServerSpeechRequest) -> ServerTtsAudioResult

internal typealias ServerSpeechStreamer = suspend (ServerSpeechRequest, suspend (Int, ByteString) -> Unit) -> StreamedSpeech

/** Scoped to the current Dashboard account. File synthesis and PCM are both per paragraph. */
internal object ListeningServerTtsBridge {
    @Volatile
    var synthesizer: ServerTtsSynthesizer? = null

    @Volatile
    var streamer: ServerSpeechStreamer? = null
        private set

    var serverTtsSupportedState by mutableStateOf(false)
        private set

    fun configure(
        supported: Boolean,
        synthesizer: ServerTtsSynthesizer?,
        streamer: ServerSpeechStreamer? = null,
    ) {
        this.synthesizer = if (supported) synthesizer else null
        this.streamer = if (supported) streamer else null
        serverTtsSupportedState = supported && synthesizer != null
    }

    fun clearForAccountSwitch(cacheDir: File? = null) {
        synthesizer = null
        streamer = null
        serverTtsSupportedState = false
        if (cacheDir != null) {
            cleanupServerTtsCache(cacheDir)
        }
    }
}

internal fun sanitizeServerTtsExtension(raw: String): String {
    val clean = raw.trim().lowercase().removePrefix(".")
    return if (clean in SERVER_TTS_ALLOWED_EXTENSIONS) clean else "mp3"
}

internal fun writeServerTtsTempAudio(
    cacheDir: File,
    bytes: ByteArray,
    extension: String = "mp3",
): File? {
    if (bytes.isEmpty() || bytes.size.toLong() > SERVER_TTS_MAX_AUDIO_BYTES) return null
    return reserveSpeechFile(cacheDir, extension) { file -> file.writeBytes(bytes) }
}

private fun reserveSpeechFile(
    cacheDir: File,
    extension: String,
    write: (File) -> Unit,
): File? {
    val ext = sanitizeServerTtsExtension(extension)
    val dir = File(cacheDir, SERVER_TTS_CACHE_SUBDIR)
    return runCatching {
        if (!dir.exists()) check(dir.mkdirs() || dir.isDirectory)
        val file = File(dir, "tts_${UUID.randomUUID()}.$ext")
        TemporaryUse.reserve(file)
        try {
            write(file)
            file
        } catch (failure: Exception) {
            TemporaryUse.discard(file)
            throw failure
        }
    }.getOrNull()
}

internal fun deleteServerTtsTempAudio(file: File?) = TemporaryUse.discard(file)

internal fun cleanupServerTtsCache(cacheDir: File) {
    val dir = File(cacheDir, SERVER_TTS_CACHE_SUBDIR)
    if (!dir.exists() || !dir.isDirectory) return
    runCatching {
        dir.listFiles()?.forEach { file ->
            if (speechPlaybackName.matches(file.name)) TemporaryUse.discard(file)
        }
    }
}

internal data class ListeningVoiceCandidate(
    val name: String,
    val locale: Locale,
    val isNetworkRequired: Boolean,
    val installed: Boolean,
    val quality: Int = Voice.QUALITY_NORMAL,
)

internal sealed interface ListeningVoiceDecision {
    data class UseOffline(
        val candidate: ListeningVoiceCandidate,
    ) : ListeningVoiceDecision

    data class UseOnline(
        val candidate: ListeningVoiceCandidate,
    ) : ListeningVoiceDecision

    data class MissingOfflineBlocked(
        val locale: Locale,
        val userMessage: String,
    ) : ListeningVoiceDecision

    data class MissingOfflineAndNoNetwork(
        val locale: Locale,
        val userMessage: String,
    ) : ListeningVoiceDecision

    data class NoVoiceAvailable(
        val locale: Locale,
        val userMessage: String,
    ) : ListeningVoiceDecision
}

/**
 * Pure offline-first TTS voice selection policy.
 *
 * Red line: when [allowOnlineFallback] is `false` (default), NEVER returns an online voice.
 * Only after the user explicitly enables system online fallback and the device is online may
 * a matching network voice be selected when no local offline voice pack is installed.
 */
internal fun selectListeningVoice(
    candidates: List<ListeningVoiceCandidate>,
    currentVoice: ListeningVoiceCandidate?,
    locale: Locale,
    allowOnlineFallback: Boolean,
    isNetworkAvailable: Boolean,
): ListeningVoiceDecision {
    fun matchesLanguage(v: ListeningVoiceCandidate): Boolean = v.locale.language.equals(locale.language, ignoreCase = true)

    fun scoreVoice(voice: ListeningVoiceCandidate): Long {
        val exactLocale = if (voice.locale == locale) 1_000_000L else 0L
        val exactCountry =
            if (locale.country.isNotBlank() && voice.locale.country.equals(locale.country, ignoreCase = true)) {
                100_000L
            } else {
                0L
            }
        val installedBonus = if (voice.installed) 10_000L else 0L
        return exactLocale + exactCountry + installedBonus + voice.quality.coerceIn(0, 9_999)
    }

    val offlineMatches =
        candidates.filter { !it.isNetworkRequired && it.installed && matchesLanguage(it) }
    val currentOffline =
        currentVoice?.takeIf { !it.isNetworkRequired && it.installed && matchesLanguage(it) }
    val bestOffline =
        if (currentOffline != null && currentOffline.locale == locale) {
            currentOffline
        } else {
            offlineMatches.maxByOrNull(::scoreVoice) ?: currentOffline
        }
    if (bestOffline != null) {
        return ListeningVoiceDecision.UseOffline(bestOffline)
    }

    val displayLang = locale.getDisplayLanguage(Locale.SIMPLIFIED_CHINESE).ifBlank { locale.language }
    if (!allowOnlineFallback) {
        return ListeningVoiceDecision.MissingOfflineBlocked(
            locale = locale,
            userMessage = "缺少可用的${displayLang}离线语音，请在系统文字转语音设置中安装后重试，或在下方切换朗读引擎",
        )
    }

    if (!isNetworkAvailable) {
        return ListeningVoiceDecision.MissingOfflineAndNoNetwork(
            locale = locale,
            userMessage = "当前离线且缺少${displayLang}离线语音包，联网后可重试",
        )
    }

    val onlineMatches =
        candidates.filter { it.isNetworkRequired && matchesLanguage(it) }
    val currentOnline =
        currentVoice?.takeIf { it.isNetworkRequired && matchesLanguage(it) }
    val bestOnline =
        if (currentOnline != null && currentOnline.locale == locale) {
            currentOnline
        } else {
            onlineMatches.maxByOrNull(::scoreVoice) ?: currentOnline
        }
    if (bestOnline != null) {
        return ListeningVoiceDecision.UseOnline(bestOnline)
    }

    return ListeningVoiceDecision.NoVoiceAvailable(
        locale = locale,
        userMessage = "缺少可用的${displayLang}语音，请在系统文字转语音设置中检查后重试",
    )
}

internal fun isAppliedVoiceAllowed(
    appliedVoiceIsNetwork: Boolean?,
    allowOnlineFallback: Boolean,
    appliedVoiceInstalled: Boolean = true,
): Boolean = allowOnlineFallback || (appliedVoiceIsNetwork == false && appliedVoiceInstalled)

internal sealed interface AppliedVoiceCheckResult {
    data object Allowed : AppliedVoiceCheckResult

    data class Blocked(
        val userMessage: String,
    ) : AppliedVoiceCheckResult
}

internal fun verifyAppliedListeningVoice(
    appliedVoice: ListeningVoiceCandidate?,
    locale: Locale,
    allowOnlineFallback: Boolean,
): AppliedVoiceCheckResult {
    if (allowOnlineFallback) return AppliedVoiceCheckResult.Allowed
    val displayLang = locale.getDisplayLanguage(Locale.SIMPLIFIED_CHINESE).ifBlank { locale.language }
    if (appliedVoice == null) {
        return AppliedVoiceCheckResult.Blocked(
            "缺少可用的${displayLang}离线语音，离线语音尚未就绪，已暂停并保留当前朗读位置",
        )
    }
    if (!appliedVoice.installed) {
        return AppliedVoiceCheckResult.Blocked(
            "缺少可用的${displayLang}离线语音，当前音色尚未安装完成，已暂停并保留当前朗读位置",
        )
    }
    if (appliedVoice.isNetworkRequired) {
        return AppliedVoiceCheckResult.Blocked(
            "缺少可用的${displayLang}离线语音，已阻止静默切换在线语音",
        )
    }
    return AppliedVoiceCheckResult.Allowed
}

internal fun dispatchListeningParagraph(
    paragraph: String,
    locale: Locale,
    candidates: List<ListeningVoiceCandidate>,
    currentVoice: ListeningVoiceCandidate?,
    allowOnlineFallback: Boolean,
    isNetworkAvailable: Boolean,
    applyVoice: (candidateName: String) -> Boolean,
    readAppliedVoice: () -> ListeningVoiceCandidate?,
    onClearMissingOffline: () -> Unit,
    onRecordMissingOffline: (Locale) -> Unit,
    onFail: (String) -> Unit,
    preferredVoice: VoiceChoice.Installed? = null,
    systemEngine: String? = null,
    onSpeak: (String) -> Boolean,
): Boolean {
    // A pinned voice is a choice for its own language. Other languages still use the
    // configured offline-first policy. Never substitute another engine for this pin.
    val pinned = preferredVoice?.takeIf { Locale.forLanguageTag(it.localeTag).language == locale.language }
    val decision =
        if (pinned != null) {
            val installed = candidates.singleOrNull { pinned.matches(systemEngine, it) }
            if (installed == null) {
                onFail("所选音色不可用，请在语音偏好中重新选择或改为自动匹配")
                return false
            }
            ListeningVoiceDecision.UseOffline(installed)
        } else {
            selectListeningVoice(
                candidates = candidates,
                currentVoice = currentVoice,
                locale = locale,
                allowOnlineFallback = allowOnlineFallback,
                isNetworkAvailable = isNetworkAvailable,
            )
        }
    val selectedName =
        when (decision) {
            is ListeningVoiceDecision.UseOffline -> {
                onClearMissingOffline()
                decision.candidate.name
            }
            is ListeningVoiceDecision.UseOnline -> {
                onClearMissingOffline()
                decision.candidate.name
            }
            is ListeningVoiceDecision.MissingOfflineBlocked -> {
                onRecordMissingOffline(decision.locale)
                onFail(decision.userMessage)
                return false
            }
            is ListeningVoiceDecision.MissingOfflineAndNoNetwork -> {
                onRecordMissingOffline(decision.locale)
                onFail(decision.userMessage)
                return false
            }
            is ListeningVoiceDecision.NoVoiceAvailable -> {
                onRecordMissingOffline(decision.locale)
                onFail(decision.userMessage)
                return false
            }
        }
    val displayLang = locale.getDisplayLanguage(Locale.SIMPLIFIED_CHINESE).ifBlank { locale.language }
    if (!applyVoice(selectedName)) {
        onRecordMissingOffline(locale)
        onFail("缺少可用的${displayLang}离线语音，请在系统文字转语音设置中安装后重试")
        return false
    }
    val appliedVoice = readAppliedVoice()
    if (pinned != null && !pinned.matches(systemEngine, appliedVoice)) {
        onFail("本机没有应用所选音色，已保留当前朗读位置")
        return false
    }
    when (val check = verifyAppliedListeningVoice(appliedVoice, locale, allowOnlineFallback)) {
        AppliedVoiceCheckResult.Allowed -> Unit
        is AppliedVoiceCheckResult.Blocked -> {
            onRecordMissingOffline(locale)
            onFail(check.userMessage)
            return false
        }
    }
    if (!onSpeak(paragraph)) {
        onFail("本段朗读失败，请检查系统文字转语音设置")
        return false
    }
    return true
}

internal class ListeningGenerationGate(
    private val currentGeneration: () -> Long,
    private val acceptsGeneration: (Long) -> Boolean,
) {
    fun shouldDispatch(callbackGeneration: Long): Boolean =
        callbackGeneration == currentGeneration() && acceptsGeneration(callbackGeneration)
}

/** Playback starts from a user action. Process death leaves a paused queue at its last confirmed paragraph. */
class ListeningService : Service() {
    private val queueTitle get() = "${getString(R.string.app_name)} 收听队列"
    private val handler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val attributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    private lateinit var focus: AudioFocusRequest
    private lateinit var media: MediaSession
    private var engine: TextToSpeech? = null
    private var enginePackage: String? = null
    private var engineAttempt = 0L
    private var spokenRevision = 0L
    private var removeRouteMonitor: (() -> Unit)? = null
    private val expireSynthesis = Runnable { if (ownsQueue(owner) && ListeningQueue.requiresHeadphones) ListeningQueue.pause() }
    private var filePlayer: MediaPlayer? = null
    private var playbackFile: File? = null
    private var serverSynthJob: Job? = null
    private var livePlayer: StreamingSpeaker? = null
    private var ready = false
    private var focused = false
    private var foreground = false
    private var alive = true
    private var owner = 0L
    private var started = false
    private var sequence = 0L
    private var utterance: String? = null
    private var activeItem: ListeningItem? = null
    private val expirePause = Runnable { if (ownsQueue(owner)) finishPlayback() }
    private val expireInit = Runnable { if (ownsQueue(owner) && !ready && ListeningQueue.playing) ListeningQueue.fail("手机朗读引擎未响应，请重试") }
    private val headphones =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) {
                if (ownsQueue(owner) && intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) ListeningQueue.pause()
            }
        }

    override fun onCreate() {
        super.onCreate()
        ListeningQueue.service = this
        cleanupServerTtsCache(cacheDir)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "收听队列", NotificationManager.IMPORTANCE_LOW))
        bind(ListeningQueue.generation)
        ContextCompat.registerReceiver(
            this,
            headphones,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun ownsQueue(generation: Long) =
        alive && owner == generation && ListeningQueue.service === this && ListeningQueue.acceptsGeneration(generation)

    private fun clearSpeechPlayback() {
        handler.removeCallbacks(expireSynthesis)
        runCatching { removeRouteMonitor?.invoke() }
        removeRouteMonitor = null
        livePlayer?.close()
        livePlayer = null
        serverSynthJob?.cancel()
        serverSynthJob = null
        val player = filePlayer
        filePlayer = null
        if (player != null) {
            runCatching { player.setOnPreparedListener(null) }
            runCatching { player.setOnCompletionListener(null) }
            runCatching { player.setOnErrorListener(null) }
            runCatching { if (player.isPlaying) player.stop() }
            runCatching { player.reset() }
            runCatching { player.release() }
        }
        deleteServerTtsTempAudio(playbackFile)
        playbackFile = null
    }

    private fun bind(generation: Long) {
        if (::media.isInitialized) {
            if (owner == generation) return
            handler.removeCallbacksAndMessages(null)
            utterance = null
            activeItem = null
            ListeningVoiceSettings.clearMissingOffline()
            clearSpeechPlayback()
            cleanupServerTtsCache(cacheDir)
            releaseEngine()
            abandonFocus()
            media.release()
        }
        owner = generation
        focus =
            AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener({ if (it < 0 && ownsQueue(generation)) ListeningQueue.pause() }, handler)
                .build()
        media =
            MediaSession(this, "HermesListening").apply {
                setCallback(
                    object : MediaSession.Callback() {
                        override fun onPlay() {
                            if (!ownsQueue(generation)) return
                            if (!ListeningQueue.inBriefPlayback) {
                                ListeningQueue.items.firstOrNull()?.let {
                                    ListeningQueue.play(
                                        this@ListeningService,
                                        it.id,
                                    )
                                }
                            }
                        }

                        override fun onPause() {
                            if (ownsQueue(generation)) ListeningQueue.pause()
                        }

                        override fun onStop() {
                            if (!ownsQueue(generation)) return
                            ListeningQueue.pause()
                            finishPlayback()
                        }
                    },
                    handler,
                )
                setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, queueTitle).build())
                isActive = true
            }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val generation = intent?.listeningGeneration()
        if (generation == null || !ListeningQueue.acceptsGeneration(generation)) {
            if (intent?.action != PAUSE && !foreground) {
                startForeground(NOTIFICATION, notification(false))
                stopForeground(STOP_FOREGROUND_DETACH)
            }
            if (!started || !ownsQueue(owner)) finishPlayback()
            return START_NOT_STICKY
        }
        bind(generation)
        started = true
        val id = intent.getStringExtra("item")
        val current = ListeningQueue.currentItem
        if (intent.action == PAUSE) {
            if (current == null) {
                finishPlayback()
            } else if (id == current.id) {
                ListeningQueue.pause()
            }
            return START_NOT_STICKY
        }
        if (intent.action == RESUME) ListeningQueue.resumeCurrent(id)
        startForeground(NOTIFICATION, notification(ListeningQueue.playing))
        foreground = true
        when {
            current == null || !ListeningQueue.playing || !ListeningQueue.allowed(current.source) -> finishPlayback()
            id == current.id -> {
                handler.removeCallbacks(expirePause)
                if (ListeningQueue.headphoneRoute?.available(audio) == false) {
                    ListeningQueue.pause()
                    return START_NOT_STICKY
                }
                if (!focused) {
                    val gain =
                        if (ListeningQueue.inBriefPlayback) {
                            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                        } else {
                            AudioManager.AUDIOFOCUS_GAIN
                        }
                    if (focus.focusGain != gain) focus = AudioFocusRequest.Builder(focus).setFocusGain(gain).build()
                    focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
                if (!focused) {
                    ListeningQueue.fail("当前音频正在使用中，请稍后继续收听")
                } else {
                    speak()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun releaseEngine() {
        handler.removeCallbacks(expireInit)
        engineAttempt++
        ready = false
        enginePackage = null
        engine?.stop()
        engine?.shutdown()
        engine = null
    }

    private fun startEngine() {
        val attempt = ++engineAttempt
        val generation = owner
        handler.postDelayed(expireInit, 15_000)
        try {
            engine =
                TextToSpeech(this) { status ->
                    handler.post {
                        if (engineAttempt != attempt || !ownsQueue(generation)) return@post
                        handler.removeCallbacks(expireInit)
                        if (status != TextToSpeech.SUCCESS) {
                            ListeningQueue.fail("手机朗读引擎不可用，请检查系统的文字转语音设置")
                            return@post
                        }
                        ready = true
                        enginePackage = engine?.defaultEngine
                        engine?.setAudioAttributes(attributes)
                        engine?.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) = Unit

                                override fun onDone(utteranceId: String?) {
                                    handler.post {
                                        val item = activeItem ?: return@post
                                        val id = utteranceId ?: return@post
                                        if (!currentLocalSpeech(generation, id, item)) return@post
                                        if (ListeningQueue.requiresHeadphones) {
                                            if (filePlayer != null) return@post
                                            handler.removeCallbacks(expireSynthesis)
                                            val clip = playbackFile
                                            if (clip == null || clip.length() !in 1..SERVER_TTS_MAX_AUDIO_BYTES) {
                                                ListeningQueue.pause()
                                                return@post
                                            }
                                            playAudioFile(clip, item, id, 1f) { currentLocalSpeech(generation, id, item) }
                                        } else if (ListeningQueue.completeParagraph(item.id, item.position)) {
                                            speak()
                                        }
                                    }
                                }

                                @Deprecated("Required by UtteranceProgressListener")
                                override fun onError(utteranceId: String?) {
                                    handler.post {
                                        if (ownsQueue(generation) &&
                                            spokenRevision == ListeningQueue.playbackRevision &&
                                            utterance != null &&
                                            utteranceId == utterance
                                        ) {
                                            ListeningQueue.fail("本段朗读失败，可以重试")
                                        }
                                    }
                                }
                            },
                        )
                        if (ListeningQueue.playing) speak()
                    }
                }
        } catch (_: RuntimeException) {
            ListeningQueue.fail("手机朗读引擎不可用，请检查系统的文字转语音设置")
        }
    }

    private fun currentLocalSpeech(
        generation: Long,
        id: String,
        item: ListeningItem,
    ): Boolean =
        ownsQueue(generation) &&
            utterance == id &&
            spokenRevision == ListeningQueue.playbackRevision &&
            ListeningQueue.playing &&
            ListeningQueue.currentItem == item &&
            ListeningQueue.allowed(item.source)

    private fun speak() {
        val item = ListeningQueue.currentItem
        if (item == null || !ListeningQueue.playing || !ListeningQueue.allowed(item.source)) {
            finishPlayback()
            return
        }
        if (ListeningQueue.headphoneRoute?.available(audio) == false) {
            ListeningQueue.pause()
            return
        }
        val voice = ListeningQueue.voiceFor(item)
        if (voice.engine == ListeningTtsEngineMode.SERVER_TTS) {
            speakWithServerTts(item)
            return
        }
        clearSpeechPlayback()
        val speech = engine
        if (speech == null || !ready) {
            if (speech == null) startEngine()
            return
        }
        val paragraph = item.paragraphs[item.position]
        val sameItem = activeItem?.id == item.id
        activeItem = item
        try {
            val language =
                if (ListeningQueue.inBriefPlayback && item.source.session == null && voice.localVoice != null) {
                    Locale.forLanguageTag(requireNotNull(voice.localVoice).localeTag)
                } else {
                    speechLocale(paragraph)
                }
            val allowOnline = voice.engine == ListeningTtsEngineMode.LOCAL_ONLINE_FALLBACK
            val voiceList = speech.voices.orEmpty().toList()
            val byName = voiceList.associateBy { it.name }
            val candidates = voiceList.map(::toCandidate)
            val currentCandidate = speech.voice?.let(::toCandidate)
            val spoken =
                dispatchListeningParagraph(
                    paragraph = paragraph,
                    locale = language,
                    candidates = candidates,
                    currentVoice = currentCandidate,
                    allowOnlineFallback = allowOnline,
                    isNetworkAvailable = isDeviceNetworkOnline(),
                    preferredVoice = voice.localVoice,
                    systemEngine = enginePackage?.takeIf { it == speech.defaultEngine },
                    applyVoice = { candidateName ->
                        val targetVoice = byName[candidateName] ?: speech.voice?.takeIf { it.name == candidateName }
                        targetVoice != null &&
                            (targetVoice == speech.voice || speech.setVoice(targetVoice) == TextToSpeech.SUCCESS)
                    },
                    readAppliedVoice = { speech.voice?.let(::toCandidate) },
                    onClearMissingOffline = { ListeningVoiceSettings.clearMissingOffline() },
                    onRecordMissingOffline = { ListeningVoiceSettings.recordMissingOffline(it) },
                    onFail = { ListeningQueue.fail(it) },
                    onSpeak = { text ->
                        spokenRevision = ListeningQueue.playbackRevision
                        utterance = (++sequence).toString()
                        when {
                            speech.setSpeechRate(voice.speed) != TextToSpeech.SUCCESS -> false
                            ListeningQueue.requiresHeadphones -> {
                                // Direct TTS has no actual output route. Keep this clip private until the player verifies it.
                                val file = reserveSpeechFile(cacheDir, "wav") { check(it.createNewFile()) }
                                playbackFile = file
                                handler.postDelayed(expireSynthesis, 60_000L)
                                file != null &&
                                    speech.synthesizeToFile(text, Bundle(), file, requireNotNull(utterance)) != TextToSpeech.ERROR
                            }
                            else -> speech.speak(text, TextToSpeech.QUEUE_FLUSH, null, utterance) != TextToSpeech.ERROR
                        }
                    },
                )
            if (spoken && (!sameItem || item.position == 0)) {
                startForeground(NOTIFICATION, notification(true))
            }
        } catch (_: RuntimeException) {
            ListeningQueue.fail("手机朗读引擎无法继续，请检查系统文字转语音设置")
        }
    }

    private fun speakWithServerTts(item: ListeningItem) {
        val request = ListeningQueue.serverRequest(item, owner)
        if (request == null) {
            ListeningQueue.fail("无法核对朗读来源，可切回本机离线语音")
            return
        }
        val synth = ListeningServerTtsBridge.synthesizer
        val stream = ListeningServerTtsBridge.streamer
        if (synth == null || request.options.liveOutput && stream == null) {
            ListeningQueue.fail("当前服务器暂不支持服务端语音合成，可切回本机离线语音")
            return
        }
        if (!isDeviceNetworkOnline()) {
            ListeningQueue.fail("当前离线，无法使用服务端语音合成，可切回本机离线语音")
            return
        }
        releaseEngine()
        clearSpeechPlayback()
        val sameItem = activeItem?.id == item.id
        activeItem = item
        val expectedUtterance = "server-${++sequence}"
        utterance = expectedUtterance
        if (!sameItem || item.position == 0) {
            startForeground(NOTIFICATION, notification(true))
        }
        serverSynthJob =
            serviceScope.launch {
                if (request.options.liveOutput) {
                    val outcome =
                        try {
                            streamParagraph(request, expectedUtterance, requireNotNull(stream))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            if (currentServerSpeech(request, expectedUtterance)) {
                                ListeningQueue.fail("流式朗读已停止，可手动重试")
                            }
                            return@launch
                        }
                    if (!currentServerSpeech(request, expectedUtterance)) return@launch
                    if (outcome == StreamedSpeech.Complete) {
                        serverSynthJob = null
                        if (ListeningQueue.completeParagraph(item.id, item.position)) speak()
                        return@launch
                    }
                    // Only an explicit pre-audio fallback can reach the whole-file endpoint.
                }
                val result =
                    withContext(Dispatchers.IO) {
                        try {
                            synth(request)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (err: Exception) {
                            ServerTtsAudioResult.Failed(err.message ?: "服务端语音合成失败")
                        }
                    }
                if (!currentServerSpeech(request, expectedUtterance)) return@launch
                when (result) {
                    is ServerTtsAudioResult.Failed -> {
                        ListeningQueue.fail("服务端合成失败，已停在当前段落，可切回本机离线语音")
                    }
                    is ServerTtsAudioResult.AudioBytes -> {
                        var staged: File? = null
                        try {
                            withContext(Dispatchers.IO) {
                                staged = writeServerTtsTempAudio(cacheDir, result.bytes, result.extension)
                            }
                            if (!currentServerSpeech(request, expectedUtterance)) return@launch
                            val tempFile = staged
                            if (tempFile == null) {
                                ListeningQueue.fail("服务端返回音频异常，可切回本机离线语音")
                                return@launch
                            }
                            playAudioFile(tempFile, item, expectedUtterance, request.options.speed) {
                                currentServerSpeech(request, expectedUtterance)
                            }
                            staged = null
                        } finally {
                            deleteServerTtsTempAudio(staged)
                        }
                    }
                }
            }
    }

    private suspend fun streamParagraph(
        request: ServerSpeechRequest,
        expectedUtterance: String,
        stream: ServerSpeechStreamer,
    ): StreamedSpeech {
        fun current() = currentServerSpeech(request, expectedUtterance)
        val player =
            StreamingSpeaker(::current) { rate ->
                AndroidSpeechSink(attributes, rate, request.options.speed, ListeningQueue.headphoneRoute, handler) {
                    if (current()) ListeningQueue.pause()
                }
            }
        livePlayer = player
        return try {
            val outcome = stream(request, player::write)
            if (outcome == StreamedSpeech.Complete) player.finish()
            outcome
        } finally {
            player.close()
            if (livePlayer === player) livePlayer = null
        }
    }

    private fun currentServerSpeech(
        request: ServerSpeechRequest,
        expectedUtterance: String,
    ) = ownsQueue(request.generation) && utterance == expectedUtterance && request.profileIfCurrent() != null

    private fun playAudioFile(
        file: File,
        item: ListeningItem,
        expectedUtterance: String,
        speed: Float,
        current: () -> Boolean,
    ) {
        playbackFile = file
        val route = ListeningQueue.headphoneRoute

        fun fail() {
            clearSpeechPlayback()
            if (current()) {
                if (route != null) {
                    ListeningQueue.pause()
                } else {
                    ListeningQueue.fail("服务端音频播放失败，可切回本机离线语音")
                }
            }
        }
        try {
            val player = MediaPlayer()
            filePlayer = player
            player.setAudioAttributes(attributes)
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { prepared ->
                if (filePlayer !== prepared) return@setOnPreparedListener
                if (!current()) {
                    clearSpeechPlayback()
                    return@setOnPreparedListener
                }
                try {
                    if (route != null) {
                        if (Build.VERSION.SDK_INT < 28 || !route.available(audio)) {
                            ListeningQueue.pause()
                            return@setOnPreparedListener
                        }
                        prepared.setVolume(0f, 0f)
                    }
                    // Nonzero playback speed starts the player, so the mute must already be applied.
                    if (speed == 1f) prepared.start() else prepared.playbackParams = prepared.playbackParams.setSpeed(speed)
                    if (route != null && Build.VERSION.SDK_INT >= 28) {
                        removeRouteMonitor =
                            route.monitor(
                                prepared,
                                handler,
                                current = { filePlayer === prepared && current() },
                                stop = { ListeningQueue.pause() },
                            )
                    }
                } catch (_: Exception) {
                    fail()
                }
            }
            player.setOnCompletionListener { ended ->
                if (filePlayer !== ended || utterance != expectedUtterance) return@setOnCompletionListener
                clearSpeechPlayback()
                if (current() && ListeningQueue.completeParagraph(item.id, item.position)) speak()
            }
            player.setOnErrorListener { failed, _, _ ->
                if (filePlayer === failed && utterance == expectedUtterance) fail()
                true
            }
            player.prepareAsync()
        } catch (_: Exception) {
            fail()
        }
    }

    private fun isDeviceNetworkOnline(): Boolean =
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            val caps = if (active != null) cm.getNetworkCapabilities(active) else null
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } catch (_: RuntimeException) {
            false
        }

    internal fun pausePlayback() {
        utterance = null
        activeItem = null
        clearSpeechPlayback()
        engine?.stop()
        abandonFocus()
        if (foreground) {
            startForeground(NOTIFICATION, notification(false))
            stopForeground(STOP_FOREGROUND_DETACH)
            foreground = false
        }
        handler.removeCallbacks(expirePause)
        handler.postDelayed(expirePause, 300_000)
    }

    internal fun finishPlayback() {
        handler.removeCallbacks(expirePause)
        handler.removeCallbacks(expireInit)
        utterance = null
        activeItem = null
        clearSpeechPlayback()
        cleanupServerTtsCache(cacheDir)
        engine?.stop()
        abandonFocus()
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        notifications.cancel(NOTIFICATION)
        stopSelf()
    }

    private fun abandonFocus() {
        if (focused) audio.abandonAudioFocusRequest(focus)
        focused = false
    }

    private fun notification(playing: Boolean): Notification {
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        media.setPlaybackState(
            PlaybackState
                .Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP,
                ).setState(
                    state,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    if (playing) {
                        ListeningQueue.currentItem?.let { ListeningQueue.voiceFor(it).speed }
                            ?: 1f
                    } else {
                        0f
                    },
                ).build(),
        )
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val data = Uri.fromParts("mo-listening", owner.toString(), null)
        val action =
            Intent(
                this,
                ListeningService::class.java,
            ).setAction(if (playing) PAUSE else RESUME)
                .setData(data)
                .putExtra(LISTENING_GENERATION, owner)
                .putExtra("item", ListeningQueue.currentItem?.id)
        val control =
            if (playing) {
                PendingIntent.getService(
                    this,
                    0,
                    action,
                    flags,
                )
            } else {
                PendingIntent.getForegroundService(this, 0, action, flags)
            }
        val open =
            Intent(
                this,
                MainActivity::class.java,
            ).setAction(OPEN_LISTENING_QUEUE).setData(data).putExtra(LISTENING_GENERATION, owner)
        val icon = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        return Notification
            .Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_listening)
            .setContentTitle(queueTitle)
            .setContentText(if (playing) "正在朗读" else "已暂停")
            .setContentIntent(PendingIntent.getActivity(this, 0, open, flags))
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setStyle(Notification.MediaStyle().setMediaSession(media.sessionToken).setShowActionsInCompactView(0))
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, icon), if (playing) "暂停" else "继续", control).build())
            .build()
    }

    override fun onDestroy() {
        alive = false
        utterance = null
        activeItem = null
        handler.removeCallbacksAndMessages(null)
        clearSpeechPlayback()
        cleanupServerTtsCache(cacheDir)
        serviceScope.cancel()
        unregisterReceiver(headphones)
        abandonFocus()
        releaseEngine()
        if (::media.isInitialized) media.release()
        if (ListeningQueue.service === this) notifications.cancel(NOTIFICATION)
        ListeningQueue.stopped(this, owner.takeIf { started })
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "mo-listening"
        const val NOTIFICATION = 0x4D4F4C
        const val PAUSE = "app.hermes.android.listening.PAUSE"
        const val RESUME = "app.hermes.android.listening.RESUME"
    }
}

internal const val OPEN_LISTENING_QUEUE = "app.hermes.android.listening.OPEN"
internal const val LISTENING_GENERATION = "app.hermes.android.listening.GENERATION"

internal fun Intent.listeningGeneration(): Long? = if (hasExtra(LISTENING_GENERATION)) getLongExtra(LISTENING_GENERATION, 0L) else null

internal fun speechLocale(text: String): Locale {
    val language = Locale.getDefault()
    return when {
        text.any { it in '\u3040'..'\u30ff' } -> Locale.JAPANESE
        text.any { it in '\u3400'..'\u9fff' } -> if (language.language == "zh") language else Locale.SIMPLIFIED_CHINESE
        language.language == "zh" && text.any { it in 'a'..'z' || it in 'A'..'Z' } -> Locale.ENGLISH
        else -> language
    }
}

internal fun toCandidate(voice: Voice): ListeningVoiceCandidate =
    ListeningVoiceCandidate(
        name = voice.name,
        locale = voice.locale,
        isNetworkRequired = voice.isNetworkConnectionRequired,
        installed = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty(),
        quality = voice.quality,
    )
