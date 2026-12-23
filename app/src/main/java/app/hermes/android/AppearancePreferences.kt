package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal val HermesThemePackSpec.displayName: String get() = name ?: themePack.label

internal fun HermesThemePackSpec.summary(): String =
    buildList {
        add(displayName)
        add(themeMode.label)
        if (accent is AccentSelection.Preset) add(accent.swatch.label)
        if (accent is AccentSelection.Custom) add(accent.hex)
        if (reduceMotion) add("减少动态效果")
    }.joinToString(" · ")

internal fun HermesThemePackSpec.forMode(minimal: Boolean): HermesThemePackSpec =
    if (minimal) HermesThemePackSpec(reduceMotion = true) else this

/** A built-in palette is independent from installed themes sharing that same palette. */
internal fun HermesThemePackSpec.withThemePack(pack: HermesThemePack): HermesThemePackSpec =
    copy(
        themePack = pack,
        name = null,
        source = "builtin",
        accent = AccentSelection.ThemeDefault,
        tintBackground = true,
        customLight = null,
        customDark = null,
        skinEtag = null,
        installedKey = null,
    )

/** Installed items are immutable snapshots. Editing the active copy detaches it from the saved item. */
private fun HermesThemePackSpec.asSelection(): HermesThemePackSpec =
    if (installedKey == null || installedKey == forInstallation().installedKey) this else copy(installedKey = null)

/** The window, settings, chat and gallery observe one native Compose theme specification. */
class HermesThemePreferences(
    internal val storage: SharedPreferences,
    private val hasWallpaper: (String) -> Boolean = { false },
) {
    var config by mutableStateOf(load(KEY_ACTIVE) ?: HermesThemePackSpec())
        private set

    var favorite by mutableStateOf(load(KEY_FAVORITE))
        private set

    private fun load(key: String): HermesThemePackSpec? {
        val raw = storage.getString(key, null) ?: return null
        return runCatching { localSpec(readThemeManifest(raw)) }.getOrNull()
    }

    internal fun localSpec(manifest: JSONObject): HermesThemePackSpec {
        val spec = decodeThemeManifest(manifest, local = true)
        val photo = spec.wallpaperSha256
        return if (photo != null && !hasWallpaper(photo)) {
            spec.copy(wallpaperKind = HermesWallpaperKind.Plain, wallpaperSha256 = null, installedKey = null)
        } else {
            spec.asSelection()
        }
    }

    internal fun saveFavorite(): Boolean {
        val current = config
        val changes = PreferenceChanges()
        changes.stage(storage, mapOf(KEY_FAVORITE to current.toManifestJson(local = true).toString())) { favorite = current }
        return changes.save()
    }

    internal fun useAppearance(value: HermesThemePackSpec): Boolean {
        if (config == value) return true
        val changes = PreferenceChanges()
        stageTransfer(changes, value)
        return changes.save()
    }

    internal fun stageTransfer(
        changes: PreferenceChanges,
        next: HermesThemePackSpec,
    ) {
        val selection = next.asSelection()
        changes.stage(storage, mapOf(KEY_ACTIVE to selection.toManifestJson(local = true).toString())) { config = selection }
    }

    fun summary(): String = config.summary()

    companion object {
        const val PREFS_NAME = "hermes_compose_themes"
        private const val KEY_ACTIVE = "active_spec"
        private const val KEY_FAVORITE = "favorite_spec"

        fun create(context: Context): HermesThemePreferences =
            HermesThemePreferences(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                context.wallpaperImages()::contains,
            )
    }
}

/** Additions and the active theme commit together. Names and palette IDs never identify an installation. */
internal class ThemeLibrary(
    private val preferences: HermesThemePreferences,
) {
    private val entries = MutableStateFlow(loadInstalled())
    val installed: StateFlow<List<HermesThemePackSpec>> = entries.asStateFlow()

    fun select(pack: HermesThemePackSpec): Boolean = preferences.useAppearance(pack)

    fun install(packs: List<HermesThemePackSpec>): Boolean {
        if (packs.isEmpty()) return false
        val additions =
            runCatching {
                packs.map { pack ->
                    val manifest = readThemeManifest(pack.toManifestJson(includePhoto = true).toString())
                    decodeThemeManifest(manifest, local = true).forInstallation()
                }
            }.getOrNull() ?: return false
        val updated = (entries.value + additions).distinctBy { it.installedKey }
        val selection = additions.first()
        if (updated == entries.value && selection == preferences.config) return true
        val changes = PreferenceChanges()
        if (updated != entries.value) stageInstalled(changes, updated)
        if (selection != preferences.config) preferences.stageTransfer(changes, selection)
        return changes.save()
    }

    fun removeInstalled(key: String): Boolean {
        val remaining = entries.value.filterNot { it.installedKey == key }
        if (remaining.size == entries.value.size) return false
        val changes = PreferenceChanges()
        stageInstalled(changes, remaining)
        if (preferences.config.installedKey == key) {
            preferences.stageTransfer(changes, preferences.config.withThemePack(HermesThemePack.Window))
        }
        return changes.save()
    }

    private fun stageInstalled(
        changes: PreferenceChanges,
        updated: List<HermesThemePackSpec>,
    ) {
        val serialized = JSONArray().apply { updated.forEach { put(it.toManifestJson(local = true)) } }.toString()
        changes.stage(preferences.storage, mapOf(KEY_INSTALLED to serialized)) { entries.value = updated }
    }

    private fun loadInstalled(): List<HermesThemePackSpec> {
        val raw = preferences.storage.getString(KEY_INSTALLED, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until array.length())
            .mapNotNull { index ->
                runCatching { preferences.localSpec(array.getJSONObject(index)).forInstallation() }.getOrNull()
            }.distinctBy { it.installedKey }
    }

    fun applySyncedSkin(skin: CanonicalSkinDocument): Boolean {
        if (!skin.etag.isNullOrBlank() && skin.etag == preferences.config.skinEtag) return false
        return install(listOf(skin.toThemeSpec().colorsOn(preferences.config)))
    }

    private companion object {
        const val KEY_INSTALLED = "installed_specs"
    }
}

val LocalHermesAppearance = compositionLocalOf { HermesThemePackSpec() }

val LocalHermesThemePreferences = staticCompositionLocalOf<HermesThemePreferences?> { null }

internal val LocalThemeLibrary = staticCompositionLocalOf<ThemeLibrary?> { null }
