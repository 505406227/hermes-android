package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

internal enum class VoiceInputMode(
    val label: String,
) {
    Hermes("跟随 Hermes"),
    System("系统口述"),
}

internal enum class AutoRead(
    val label: String,
) {
    Off("关闭"),
    Output("全部设备"),
    Headphones("仅耳机"),
}

internal sealed interface VoiceChoice {
    data object Auto : VoiceChoice

    data class Installed(
        val engine: String,
        val name: String,
        val localeTag: String,
    ) : VoiceChoice {
        val valid get() = engine.isNotBlank() && name.isNotBlank() && Locale.forLanguageTag(localeTag).language.isNotBlank()

        fun matches(
            systemEngine: String?,
            candidate: ListeningVoiceCandidate?,
        ): Boolean =
            valid &&
                engine == systemEngine &&
                candidate != null &&
                candidate.installed &&
                !candidate.isNetworkRequired &&
                name == candidate.name &&
                localeTag == candidate.locale.toLanguageTag()
    }
}

/** Rate is stored in tenths, so selecting 1.3× does not accumulate floating-point drift. */
internal data class VoiceOptions(
    val input: VoiceInputMode = VoiceInputMode.Hermes,
    val engine: ListeningTtsEngineMode = ListeningTtsEngineMode.LOCAL_OFFLINE,
    val rate: Int = 10,
    val voice: VoiceChoice = VoiceChoice.Auto,
    val skipCode: Boolean = true,
    val stopOnSilence: Boolean = false,
    val pauseMs: Int = 1_250,
    val sendFinal: Boolean = false,
    val autoRead: AutoRead = AutoRead.Off,
    val streamInput: Boolean = false,
    val streamOutput: Boolean = false,
) {
    val liveInput get() = input == VoiceInputMode.Hermes && streamInput
    val liveOutput get() = engine == ListeningTtsEngineMode.SERVER_TTS && streamOutput
    val speed: Float get() = rate / 10f
    val speedLabel: String get() = "${rate / 10}.${rate % 10}×"
    val localVoice: VoiceChoice.Installed? get() =
        if (engine == ListeningTtsEngineMode.SERVER_TTS) null else voice as? VoiceChoice.Installed

    fun samePlayback(other: VoiceOptions): Boolean =
        engine == other.engine &&
            rate == other.rate &&
            localVoice == other.localVoice &&
            skipCode == other.skipCode &&
            liveOutput == other.liveOutput
}

/** Null means follow the parent. Auto is a deliberate choice and can override a pinned parent voice. */
internal data class VoiceOverrides(
    val input: VoiceInputMode? = null,
    val engine: ListeningTtsEngineMode? = null,
    val rate: Int? = null,
    val voice: VoiceChoice? = null,
    val skipCode: Boolean? = null,
    val stopOnSilence: Boolean? = null,
    val pauseMs: Int? = null,
    val sendFinal: Boolean? = null,
    val autoRead: AutoRead? = null,
    val streamInput: Boolean? = null,
    val streamOutput: Boolean? = null,
) {
    val valid get() =
        (rate == null || rate in 5..20) &&
            (voice !is VoiceChoice.Installed || voice.valid) &&
            (pauseMs == null || pauseMs in 500..5_000 && pauseMs % 250 == 0)

    fun resolve(parent: VoiceOptions = VoiceOptions()) =
        VoiceOptions(
            input ?: parent.input,
            engine ?: parent.engine,
            rate ?: parent.rate,
            voice ?: parent.voice,
            skipCode ?: parent.skipCode,
            stopOnSilence ?: parent.stopOnSilence,
            pauseMs ?: parent.pauseMs,
            sendFinal ?: parent.sendFinal,
            autoRead ?: parent.autoRead,
            streamInput ?: parent.streamInput,
            streamOutput ?: parent.streamOutput,
        )

    fun offline() =
        copy(
            engine = engine?.takeIf { it == ListeningTtsEngineMode.LOCAL_OFFLINE },
            sendFinal = sendFinal?.takeUnless { it },
            autoRead = autoRead?.takeIf { it == AutoRead.Off },
            streamInput = streamInput?.takeUnless { it },
            streamOutput = streamOutput?.takeUnless { it },
        )

    fun encode(): String =
        JSONObject()
            .apply {
                input?.let { put("input", it.name) }
                engine?.let { put("engine", it.wire) }
                rate?.let { put("rate", it) }
                skipCode?.let { put("skipCode", it) }
                stopOnSilence?.let { put("stopOnSilence", it) }
                pauseMs?.let { put("pauseMs", it) }
                sendFinal?.let { put("sendFinal", it) }
                autoRead?.let { put("autoRead", it.name) }
                streamInput?.let { put("streamInput", it) }
                streamOutput?.let { put("streamOutput", it) }
                when (voice) {
                    VoiceChoice.Auto -> put("voice", "auto")
                    is VoiceChoice.Installed ->
                        put(
                            "voice",
                            JSONObject()
                                .put("engine", voice.engine)
                                .put("name", voice.name)
                                .put("locale", voice.localeTag),
                        )
                    null -> Unit
                }
            }.toString()

    companion object {
        fun decode(raw: String): VoiceOverrides =
            runCatching {
                val item = StrictJsonReader(raw).read() as JSONObject
                val voice =
                    when (val choice = item.opt("voice")) {
                        null -> null
                        "auto" -> VoiceChoice.Auto
                        is JSONObject ->
                            VoiceChoice.Installed(
                                choice.getString("engine"),
                                choice.getString("name"),
                                choice.getString("locale"),
                            )
                        else -> error("voice")
                    }
                VoiceOverrides(
                    input = if (item.has("input")) VoiceInputMode.valueOf(item.getString("input")) else null,
                    engine = if (item.has("engine")) ListeningTtsEngineMode.entries.single { it.wire == item.opt("engine") } else null,
                    rate = if (item.has("rate")) item.opt("rate") as Int else null,
                    voice = voice,
                    skipCode = if (item.has("skipCode")) item.opt("skipCode") as Boolean else null,
                    stopOnSilence = item.opt("stopOnSilence")?.let { it as Boolean },
                    pauseMs = item.opt("pauseMs")?.let { it as Int },
                    sendFinal = item.opt("sendFinal")?.let { it as Boolean },
                    autoRead = item.opt("autoRead")?.let { AutoRead.valueOf(it as String) },
                    streamInput = item.opt("streamInput")?.let { it as Boolean },
                    streamOutput = item.opt("streamOutput")?.let { it as Boolean },
                ).also { require(it.valid) }
            }.getOrElse {
                VoiceOverrides(
                    engine = ListeningTtsEngineMode.LOCAL_OFFLINE,
                    skipCode = true,
                    stopOnSilence = false,
                    sendFinal = false,
                    autoRead = AutoRead.Off,
                    streamInput = false,
                    streamOutput = false,
                )
            }
    }
}

private const val DEFAULTS = "voice.defaults"
private const val BOT = "voice.bot."
private const val OLD_MODE = "tts_engine_mode"
private const val OLD_ONLINE = "allow_online_tts"
private const val SPEECH_RATE = "voice.playback.rate"
private const val SKIP_CODE = "voice.playback.skipCode"

/** Deliberately excludes voice names, engine/network approval, input provider and Bot IDs. */
internal data class PortableSpeech(
    val rate: Int,
    val skipCode: Boolean,
) {
    init {
        require(rate in 5..20)
    }

    val summary: String
        get() = VoiceOptions(rate = rate).speedLabel + if (skipCode) " · 跳过代码块" else " · 朗读代码块"

    fun stage(
        changes: PreferenceChanges,
        prefs: SharedPreferences,
    ) {
        changes.stage(prefs, mapOf(SPEECH_RATE to rate, SKIP_CODE to skipCode))
    }

    companion object {
        fun read(prefs: SharedPreferences): PortableSpeech {
            val current = AccountVoices.read(prefs).effective(null)
            return PortableSpeech(current.rate, current.skipCode)
        }
    }
}

internal fun voicePreferenceName(owner: String): String = "mo.listening.voice." + UUID.nameUUIDFromBytes(owner.toByteArray())

internal fun Context.voicePreferences(owner: String): SharedPreferences =
    applicationContext.getSharedPreferences(voicePreferenceName(owner), Context.MODE_PRIVATE)

internal data class AccountVoices(
    val defaults: VoiceOverrides = VoiceOverrides(),
    val bots: Map<String, VoiceOverrides> = emptyMap(),
) {
    fun overrides(profile: String?) = if (profile == null) defaults else bots[profile] ?: VoiceOverrides()

    fun effective(profile: String?): VoiceOptions {
        val base = defaults.resolve()
        return bots[profile]?.resolve(base) ?: base
    }

    fun updated(
        profile: String?,
        value: VoiceOverrides,
    ): AccountVoices =
        when {
            profile == null -> copy(defaults = value)
            value == VoiceOverrides() -> copy(bots = bots - profile)
            else -> copy(bots = bots + (profile to value))
        }

    // Imports only own these two fields. Never restore network permissions or Bot state from disk here.
    fun withStoredPlayback(prefs: SharedPreferences): AccountVoices {
        val stored = read(prefs).defaults
        return copy(defaults = defaults.copy(rate = stored.rate, skipCode = stored.skipCode))
    }

    fun editCurrent(
        prefs: SharedPreferences,
        profile: String?,
        current: () -> Boolean,
        transform: (VoiceOverrides) -> VoiceOverrides,
    ): AccountVoices? =
        synchronized(prefs) {
            if (!current()) return@synchronized null
            val base = withStoredPlayback(prefs)
            val choice = transform(base.overrides(profile))
            if (!choice.valid || !current()) return@synchronized null
            val next = base.updated(profile, choice)
            if (next != base && !next.save(prefs, profile)) return@synchronized null
            next.takeIf { current() }
        }

    fun save(
        prefs: SharedPreferences,
        profile: String?,
    ): Boolean {
        if (profile != null) return prefs.commitOrRestore(mapOf(BOT + profile to bots[profile]?.encode()))
        return prefs.commitOrRestore(
            mapOf(
                DEFAULTS to defaults.copy(rate = null, skipCode = null).encode(),
                SPEECH_RATE to defaults.rate,
                SKIP_CODE to defaults.skipCode,
                OLD_MODE to null,
                OLD_ONLINE to null,
            ),
        )
    }

    fun withdrawNetworkModes(prefs: SharedPreferences): AccountVoices {
        val offline = AccountVoices(defaults.offline(), bots.mapValues { it.value.offline() }.filterValues { it != VoiceOverrides() })
        val routing = offline.defaults.copy(rate = null, skipCode = null)
        val editor =
            prefs
                .edit()
                .putString(DEFAULTS, routing.encode())
                .remove(OLD_MODE)
                .remove(OLD_ONLINE)
        for (bot in bots.keys) {
            val value = offline.bots[bot]
            if (value == null) editor.remove(BOT + bot) else editor.putString(BOT + bot, value.encode())
        }
        // A failed withdrawal must never restore permission to send text over the network.
        if (!editor.commit()) editor.apply()
        return offline
    }

    companion object {
        fun read(prefs: SharedPreferences): AccountVoices {
            val fields = prefs.all
            val oldMode = fields[OLD_MODE]
            val defaults =
                when {
                    DEFAULTS in fields -> VoiceOverrides.decode(fields[DEFAULTS] as? String ?: "")
                    oldMode != null -> VoiceOverrides(engine = ListeningTtsEngineMode.entries.find { it.wire == oldMode })
                    fields[OLD_ONLINE] == true -> VoiceOverrides(engine = ListeningTtsEngineMode.LOCAL_ONLINE_FALLBACK)
                    else -> VoiceOverrides()
                }
            val bots =
                fields
                    .filterKeys { it.startsWith(BOT) && it.length > BOT.length }
                    .mapKeys { it.key.removePrefix(BOT) }
                    .mapValues { VoiceOverrides.decode(it.value as? String ?: "") }
            val portable =
                defaults.copy(
                    rate = (fields[SPEECH_RATE] as? Int)?.takeIf { it in 5..20 } ?: defaults.rate,
                    skipCode = fields[SKIP_CODE] as? Boolean ?: defaults.skipCode,
                )
            return AccountVoices(portable, bots)
        }
    }
}
