package app.hermes.android

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

internal data class ListeningVoiceCandidate(
    val name: String,
    val locale: Locale,
    val isNetworkRequired: Boolean,
    val installed: Boolean,
    val quality: Int = Voice.QUALITY_NORMAL,
)

internal fun toCandidate(voice: Voice) = ListeningVoiceCandidate(
    name = voice.name,
    locale = voice.locale,
    isNetworkRequired = voice.isNetworkConnectionRequired,
    installed = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty(),
    quality = voice.quality,
)

// Resource matching can move English to the front when a Chinese UI has no
// translated resource directory. Respect the explicit app and system language order.
internal fun Context.readingLocale(): Locale {
    if (Build.VERSION.SDK_INT >= 33) {
        val manager = getSystemService(LocaleManager::class.java)
        manager?.applicationLocales?.get(0)?.let { return it }
        manager?.systemLocales?.get(0)?.let { return it }
    }
    return Resources.getSystem().configuration.locales[0] ?: Locale.getDefault()
}

internal fun Locale.speechLanguage() = when (val id = language.lowercase(Locale.ROOT)) {
    "zho", "chi", "cmn" -> "zh"
    "eng" -> "en"
    "jpn" -> "ja"
    else -> id
}

/** Neither an empty getVoices() nor a successful language check proves a voice is offline. */
internal interface SystemVoiceClient {
    val engine: String?
    fun current(): ListeningVoiceCandidate?
    fun choices(): List<ListeningVoiceCandidate>
    fun select(voice: ListeningVoiceCandidate): Boolean
    fun availability(language: Locale): Int?
    fun useLanguage(language: Locale): Int?
    fun embeddedOnly(language: Locale): Boolean
}

internal class AndroidVoiceClient(private val speech: TextToSpeech) : SystemVoiceClient {
    private val known = mutableMapOf<ListeningVoiceCandidate, Voice>()
    override val engine get() = query { speech.defaultEngine }

    private inline fun <T> query(block: () -> T): T? = try {
        block()
    } catch (_: RuntimeException) {
        null
    }

    private fun remember(voice: Voice) = query { toCandidate(voice).also { known[it] = voice } }

    override fun current() = query { speech.voice }?.let(::remember)

    override fun choices(): List<ListeningVoiceCandidate> = buildList {
        current()?.let(::add)
        query { speech.defaultVoice }?.let(::remember)?.let(::add)
        query { speech.voices?.toList() }.orEmpty().forEach { remember(it)?.let(::add) }
    }.distinct()

    override fun select(voice: ListeningVoiceCandidate): Boolean {
        if (current() == voice) return true
        val target = known[voice] ?: return false
        return query { speech.setVoice(target) } == TextToSpeech.SUCCESS
    }

    override fun availability(language: Locale) = query { speech.isLanguageAvailable(language) }
    override fun useLanguage(language: Locale) = query { speech.setLanguage(language) }

    // Older engines can support a language without implementing the Voice catalogue.
    @Suppress("DEPRECATION")
    override fun embeddedOnly(language: Locale): Boolean {
        val flags = query { speech.getFeatures(language) } ?: return false
        return TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS in flags &&
            TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS !in flags &&
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in flags
    }
}

internal sealed interface SpeechMatch {
    data class Ready(val embedded: Boolean = false) : SpeechMatch {
        @Suppress("DEPRECATION")
        fun parameters() = Bundle().apply {
            if (embedded) putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true")
        }
    }
    data class Unavailable(val reason: String) : SpeechMatch
}

/** Called before submitting any text. All probes operate on the selected Android engine. */
internal fun matchSystemSpeech(
    client: SystemVoiceClient,
    locale: Locale,
    preferred: VoiceChoice.Installed?,
    allowOnline: Boolean,
    connected: Boolean,
): SpeechMatch {
    val language = locale.speechLanguage()
    val label = Locale.forLanguageTag(language).getDisplayLanguage(Locale.SIMPLIFIED_CHINESE).ifBlank { "当前语言" }
    val online = allowOnline && connected
    fun ListeningVoiceCandidate.matches() = this.locale.speechLanguage() == language
    val current = client.current()
    val pinned = preferred?.takeIf { Locale.forLanguageTag(it.localeTag).speechLanguage() == language }
    if (pinned != null) {
        val unavailable = SpeechMatch.Unavailable("所选音色暂不可用，请重新选择本机音色")
        if (!pinned.valid || client.engine != pinned.engine) return unavailable
        if (pinned.matches(client.engine, current)) return SpeechMatch.Ready()
        fun listed() = client.choices().firstOrNull { pinned.matches(pinned.engine, it) }
        var selected = listed()
        if (selected == null) {
            // Some engines publish a language's voices only after loading that language.
            // Probe without text. A language default is never a substitute for the selected voice.
            val exact = Locale.forLanguageTag(pinned.localeTag)
            for (request in listOf(exact, Locale.forLanguageTag(language)).distinct()) {
                if (client.engine != pinned.engine) return unavailable
                val available = client.availability(request) ?: continue
                if (available < TextToSpeech.LANG_AVAILABLE) continue
                val loaded = client.useLanguage(request) ?: continue
                if (loaded < TextToSpeech.LANG_AVAILABLE) continue
                if (pinned.matches(client.engine, client.current())) return SpeechMatch.Ready()
                selected = listed() ?: continue
                break
            }
        }
        if (selected == null || client.engine != pinned.engine || !client.select(selected)) return unavailable
        return if (pinned.matches(client.engine, client.current())) SpeechMatch.Ready() else unavailable
    }
    if (current != null && current.locale == locale && current.installed && !current.isNetworkRequired) {
        return SpeechMatch.Ready()
    }

    var choices = client.choices().filter { it.matches() }
    val tried = mutableSetOf<ListeningVoiceCandidate>()
    fun choose(network: Boolean): Boolean {
        val available = choices.filter { it.installed && it.isNetworkRequired == network }
            .sortedWith(compareByDescending<ListeningVoiceCandidate> { it.locale == locale }
                .thenByDescending { locale.country.isNotEmpty() && locale.country == it.locale.country }
                .thenByDescending { it == current }
                .thenByDescending { it.quality })
        for (voice in available) {
            if (!tried.add(voice) || !client.select(voice)) continue
            val actual = client.current() ?: continue
            if (actual.matches() && actual.installed && (!actual.isNetworkRequired || network)) return true
        }
        return false
    }
    if (choose(network = false)) return SpeechMatch.Ready()

    val locales = listOf(locale, Locale.forLanguageTag(language)).distinct()
    var noData = false
    var unsupported = 0
    var onlineOnly = false
    for (request in locales) {
        val support = client.availability(request)
        if (support == TextToSpeech.LANG_MISSING_DATA) noData = true
        if (support == TextToSpeech.LANG_NOT_SUPPORTED) unsupported++
        if (support == null || support < TextToSpeech.LANG_AVAILABLE) continue
        val applied = client.useLanguage(request)
        if (applied == TextToSpeech.LANG_MISSING_DATA) noData = true
        if (applied == null || applied < TextToSpeech.LANG_AVAILABLE) continue
        val active = client.current()
        choices = (choices + client.choices().filter { it.matches() }).distinct()
        if (active != null && active.matches() && active.installed && !active.isNetworkRequired) return SpeechMatch.Ready()
        if (choose(network = false)) return SpeechMatch.Ready()
        // A failed setVoice may have changed the active voice. Check again before trusting it.
        val resolved = client.current()
        if (resolved != null) {
            if (!resolved.matches()) continue
            if (!resolved.installed) {
                noData = true
                continue
            }
            if (!resolved.isNetworkRequired || online) return SpeechMatch.Ready()
            onlineOnly = true
        } else if (active == null && tried.isEmpty()) {
            if (client.embeddedOnly(request)) return SpeechMatch.Ready(embedded = true)
            if (online) return SpeechMatch.Ready()
        }
    }
    if (online && choose(network = true)) return SpeechMatch.Ready()
    val networkVoice = onlineOnly || choices.any { it.installed && it.isNetworkRequired }
    val reason = when {
        networkVoice && !allowOnline -> "当前${label}音色需要联网，朗读来源设为仅离线"
        networkVoice && !connected -> "当前${label}音色需要联网，请连接网络后再试"
        noData || choices.any { !it.installed } -> "请在系统语音设置里下载${label}语音包"
        unsupported == locales.size && choices.isEmpty() -> "当前语音引擎不支持${label}"
        choices.any { it.installed && !it.isNetworkRequired } -> "系统未能启用${label}音色，请重新选择"
        !allowOnline -> "无法确认系统的${label}语音能否离线使用"
        else -> "系统暂时无法使用${label}语音"
    }
    return SpeechMatch.Unavailable(reason)
}
