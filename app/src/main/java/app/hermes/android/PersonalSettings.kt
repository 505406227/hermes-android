package app.hermes.android

import android.content.SharedPreferences
import app.hermes.android.designsystem.HermesThemePackSpec
import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_PORTABLE_SETTINGS_BYTES = 2 * 1024 * 1024
private const val SETTINGS_FORMAT = "hermes-mobile-preferences"
private const val PORTABLE_VERSION = 1

/** Keep this schema independent of account configuration and of runtime prompt values. */
internal data class PersonalSettings(
    val templates: List<SavedPrompt>,
    val appearance: HermesThemePackSpec,
    val runningInput: RunningInput,
    val transcript: TranscriptDisplayMode,
    val speech: PortableSpeech? = null,
) {
    fun export(): String {
        val raw =
            JSONObject()
                .put("format", SETTINGS_FORMAT)
                .put("version", PORTABLE_VERSION)
                .put("appearance", appearance.toManifestJson())
                .put("runningInput", runningInput.name)
                .put("transcript", transcript.name)
                .apply {
                    speech?.let {
                        put("speechRateTenths", it.rate)
                        put("skipCodeBlocks", it.skipCode)
                    }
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
    val imageMissing: Boolean,
    private val source: PersonalSettingsStore,
    val appearanceRejectedReason: String? = null,
) {
    val added get() = after.templates.drop(before.templates.size)

    fun belongsTo(store: PersonalSettingsStore) = source === store
}

private val knownPreferences =
    setOf(
        "format",
        "version",
        "appearance",
        "runningInput",
        "transcript",
        "templates",
        "speechRateTenths",
        "skipCodeBlocks",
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
) {
    fun snapshot() =
        PersonalSettings(
            templates = preferences.portablePrompts(),
            appearance = theme.storedAppearance(),
            runningInput = preferences.storedRunningInput(),
            transcript = display.storedMode(),
            speech = voices?.let(PortableSpeech::read),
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
        var appearance = before.appearance
        var imageMissing = false
        var appearanceRejectedReason: String? = null
        if (file.has("appearance")) {
            val rawAppearance = file.get("appearance")
            if (rawAppearance !is JSONObject) {
                skipped++
                appearanceRejectedReason = "外观配置格式无效"
            } else {
                val parsed = runCatching { decodeThemeManifest(readThemeManifest(rawAppearance.toString())) }
                val decoded = parsed.getOrNull()
                if (decoded != null) {
                    appearance = decoded
                    imageMissing = rawAppearance.opt("photoOmitted") == true
                } else {
                    skipped++
                    // JSON parser errors can contain the source document. Display only known messages.
                    appearanceRejectedReason =
                        if (parsed.exceptionOrNull()?.message == HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE) {
                            HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
                        } else {
                            "外观配置包含无效参数"
                        }
                }
            }
        }

        val after =
            PersonalSettings(
                templates = mergePromptLibrary(before.templates, additions),
                appearance = appearance,
                runningInput = setting("runningInput", RunningInput.entries, before.runningInput),
                speech = if (rate != null && skip != null) PortableSpeech(rate, skip) else null,
                transcript = setting("transcript", TranscriptDisplayMode.entries, before.transcript),
            )
        return ImportReview(before, after, skipped, imageMissing, this, appearanceRejectedReason)
    }

    fun confirmedExport(
        owner: String,
        proof: String,
    ): String? = snapshot().export().takeIf { exportProof(owner, it) == proof }

    /** A plan is valid only in the page that inspected it, against the same settings. */
    fun apply(
        review: ImportReview,
        current: () -> Boolean = { true },
    ): Boolean {
        val publish = applyDeferred(review, current) ?: return false
        publish()
        return true
    }

    /** Commits atomically under all involved file monitors and returns UI publication work to run on Main. */
    fun applyDeferred(
        review: ImportReview,
        current: () -> Boolean = { true },
    ): (() -> Unit)? {
        if (!review.belongsTo(this) || !current()) return null
        val before = review.before
        val after = review.after
        if (before == after || runCatching { snapshot() }.getOrNull() != before) return null
        val changes = PreferenceChanges()
        val revision = display.storedRevision()
        changes.observe(display.prefs)
        changes.observe(theme.storage)
        voices?.let(changes::observe)
        preferences.stageTransfer(changes, before, after)
        if (before.transcript != after.transcript) display.stageTransfer(changes, after.transcript)
        if (before.appearance != after.appearance) theme.stageTransfer(changes, after.appearance)
        if (before.speech != after.speech) checkNotNull(after.speech).stage(changes, checkNotNull(voices))
        // Encoding a large library can outlive another window's edit. Validate again
        // under the same per-file monitors as direct saves, before writing any file.
        return preferences.commitTransferDeferred(changes) {
            display.storedRevision() == revision && runCatching { snapshot() }.getOrNull() == before && current()
        }
    }
}
