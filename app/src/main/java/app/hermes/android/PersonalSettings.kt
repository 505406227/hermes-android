package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_PORTABLE_SETTINGS_BYTES = 2 * 1024 * 1024
private const val SETTINGS_FORMAT = "hermes-mobile-preferences"
private const val PORTABLE_VERSION = 1

/** Keep this schema independent of account configuration and of runtime prompt values. */
internal data class PersonalSettings(
    val templates: List<SavedPrompt>,
    val appearance: HermesAppearanceConfig,
    val runningInput: RunningInput,
    val transcript: TranscriptDisplayMode,
    val speech: PortableSpeech? = null,
    val assistMinutes: Int? = null,
) {
    fun export(): String {
        val raw =
            JSONObject()
                .put("format", SETTINGS_FORMAT)
                .put("version", PORTABLE_VERSION)
                .put("color", appearance.colorSource.name)
                .put("brightness", appearance.themeMode.name)
                .put("reduceMotion", appearance.reduceMotion)
                .put("reading", appearance.reading.encode())
                .put("runningInput", runningInput.name)
                .put("transcript", transcript.name)
                .apply {
                    speech?.let {
                        put("speechRateTenths", it.rate)
                        put("skipCodeBlocks", it.skipCode)
                    }
                    assistMinutes?.let { put("assistMinutes", it) }
                }.put("templates", encodePromptItems(templates))
                .toString(2)
        require(raw.encodeToByteArray().size <= MAX_PORTABLE_SETTINGS_BYTES)
        return raw
    }

    override fun toString(): String = "PersonalSettings(${templates.size})"
}

internal class ImportReview(
    val before: PersonalSettings,
    val after: PersonalSettings,
    val skipped: Int,
    val wallpaperFallback: Boolean,
    val imageMissing: Boolean,
    private val source: PersonalSettingsStore,
) {
    val added get() = after.templates.drop(before.templates.size)

    fun belongsTo(store: PersonalSettingsStore) = source === store
}

private val knownPreferences =
    setOf(
        "format",
        "version",
        "color",
        "brightness",
        "reduceMotion",
        "reading",
        "runningInput",
        "transcript",
        "templates",
        "speechRateTenths",
        "skipCodeBlocks",
        "assistMinutes",
    )

private fun preferenceFile(raw: String): JSONObject {
    require(raw.encodeToByteArray().size in 1..MAX_PORTABLE_SETTINGS_BYTES)
    val file = StrictJsonReader(raw, maxDepth = 16, maxKeys = 128, maxItems = 8192).read() as JSONObject
    require(file.get("format") == SETTINGS_FORMAT && file.get("version") == PORTABLE_VERSION)
    return file
}

internal class PersonalSettingsStore(
    private val preferences: BotProfilePreferences,
    private val display: TranscriptDisplaySettings,
    private val theme: HermesThemePreferences,
    private val voices: SharedPreferences? = null,
    private val assist: SharedPreferences? = null,
) {
    fun snapshot() =
        PersonalSettings(
            templates = preferences.portablePrompts(),
            appearance = theme.config,
            runningInput = preferences.runningInput(),
            transcript = display.choice.mode,
            speech = voices?.let(PortableSpeech::read),
            assistMinutes = assist?.let { PhoneAssistPolicy.load(it).minutes },
        )

    fun preview(raw: String): ImportReview {
        val file = preferenceFile(raw)
        val before = snapshot()
        var skipped = file.keys().asSequence().count { it !in knownPreferences }

        fun <T : Enum<T>> setting(
            name: String,
            options: List<T>,
            original: T,
        ): T {
            if (!file.has(name)) return original
            val value = file.get(name) as String
            return options.firstOrNull { it.name == value } ?: original.also { skipped++ }
        }

        val templates = if (file.has("templates")) file.getJSONArray("templates") else JSONArray()
        val additions = decodePromptItems(templates)
        val color = setting("color", HermesColorSource.entries, before.appearance.colorSource)

        fun <T> readPortable(
            name: String,
            old: T?,
            parse: (Any) -> T,
        ): T? {
            if (!file.has(name)) return old
            if (old == null) {
                skipped++
                return null
            }
            return parse(file.get(name))
        }

        val rate = readPortable("speechRateTenths", before.speech?.rate) { it as Int }
        val skip = readPortable("skipCodeBlocks", before.speech?.skipCode) { it as Boolean }
        val minutes = readPortable("assistMinutes", before.assistMinutes) { it as Int }
        require(minutes == null || minutes in 1..3)
        val reading = if (file.has("reading")) file.get("reading") as JSONObject else null
        val fallback = color == HermesColorSource.DYNAMIC && !theme.supportsDynamicColor
        val after =
            PersonalSettings(
                templates = mergePromptLibrary(before.templates, additions),
                appearance =
                    HermesAppearanceConfig(
                        colorSource = if (fallback) HermesColorSource.INDIGO else color,
                        themeMode = setting("brightness", HermesThemeMode.entries, before.appearance.themeMode),
                        reduceMotion =
                            if (file.has(
                                    "reduceMotion",
                                )
                            ) {
                                file.get("reduceMotion") as Boolean
                            } else {
                                before.appearance.reduceMotion
                            },
                        reading = reading?.let { ReadingStyle.decode(it) } ?: before.appearance.reading,
                    ),
                runningInput = setting("runningInput", RunningInput.entries, before.runningInput),
                speech = if (rate != null && skip != null) PortableSpeech(rate, skip) else null,
                assistMinutes = minutes,
                transcript = setting("transcript", TranscriptDisplayMode.entries, before.transcript),
            )
        return ImportReview(before, after, skipped, fallback, reading?.get("wall") == WallKind.Photo.name, this)
    }

    /** A plan is valid only in the page that inspected it, against the same settings. */
    fun apply(review: ImportReview): Boolean {
        if (!review.belongsTo(this)) return false
        val before = review.before
        val after = review.after
        if (before == after || runCatching { snapshot() }.getOrNull() != before) return false
        val changes = PreferenceChanges()
        preferences.stageTransfer(changes, before, after)
        if (before.transcript != after.transcript) display.stageTransfer(changes, after.transcript)
        if (before.appearance != after.appearance) theme.stageTransfer(changes, after.appearance)
        if (before.assistMinutes != after.assistMinutes) {
            PhoneAssistPolicy.stageMinutes(changes, checkNotNull(assist), checkNotNull(after.assistMinutes))
        }
        if (before.speech != after.speech) checkNotNull(after.speech).stage(changes, checkNotNull(voices))
        return changes.save()
    }
}
