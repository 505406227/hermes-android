package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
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
    if (minimal) {
        copy(
            wallpaperKind = HermesWallpaperKind.Plain,
            wallpaperSha256 = null,
            reduceMotion = true,
        )
    } else {
        this
    }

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

@Immutable
internal data class InstalledThemeEntry(
    val spec: HermesThemePackSpec,
    val scope: ThemeApplyScope,
    val origin: ThemeOrigin,
) {
    val key: String get() = requireNotNull(spec.installedKey)

    fun applyTo(base: HermesThemePackSpec): HermesThemePackSpec =
        when (scope) {
            ThemeApplyScope.ColorOnly -> spec.colorsOn(base).copy(installedKey = key)
            ThemeApplyScope.FullPack -> spec
        }

    fun toLocalJson(): JSONObject =
        spec.toManifestJson(local = true).apply {
            put("applyScope", scope.tokenKey)
            put("originKind", origin.kind.tokenKey)
            origin.detail?.takeIf { it.isNotBlank() }?.let { put("originDetail", it) }
        }
}

/** Installed items are immutable snapshots. Editing a non-color field keeps color-only items attached. */
private fun HermesThemePackSpec.asSelection(): HermesThemePackSpec =
    when {
        installedKey == null -> this
        installedKey == forInstallation(ThemeApplyScope.FullPack).installedKey -> this
        installedKey == colorPaletteKey() -> this
        else -> copy(installedKey = null)
    }

/** The window, settings, chat and gallery observe one native Compose theme specification. */
class HermesThemePreferences(
    internal val storage: SharedPreferences,
    private val hasWallpaper: (String) -> Boolean = { false },
) {
    internal fun storedAppearance(): HermesThemePackSpec = load(KEY_ACTIVE) ?: HermesThemePackSpec()

    var config by mutableStateOf(storedAppearance())
        private set

    var favorite by mutableStateOf(load(KEY_FAVORITE))
        private set

    private fun load(key: String): HermesThemePackSpec? {
        val raw = storage.getString(key, null) ?: return null
        return runCatching { localSpec(readThemeManifest(raw)) }.getOrNull()
    }

    internal fun hasCorruptStoredManifest(): Boolean =
        listOf(KEY_ACTIVE, KEY_FAVORITE).any { key ->
            val raw = storage.getString(key, null) ?: return@any false
            runCatching { localSpec(readThemeManifest(raw)) }.isFailure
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
        if (config == value && storedAppearance() == value) return true
        val changes = PreferenceChanges()
        stageTransfer(changes, value)
        return synchronized(storage) { changes.save() }
    }

    internal fun stageTransfer(
        changes: PreferenceChanges,
        next: HermesThemePackSpec,
    ) {
        val selection = next.asSelection()
        val encoded = selection.toManifestJson(local = true).toString()
        changes.stage(storage, mapOf(KEY_ACTIVE to encoded)) {
            // A newer direct edit can win before the importing page publishes its disk commit.
            if (storage.getString(KEY_ACTIVE, null) == encoded) config = selection
        }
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
    private val loadLock = Any()

    @Volatile
    private var loaded = false
    private val entryRecords = MutableStateFlow<List<InstalledThemeEntry>>(emptyList())
    private val entryRecordsFlow: StateFlow<List<InstalledThemeEntry>> = entryRecords.asStateFlow()
    private val entries = MutableStateFlow<List<HermesThemePackSpec>>(emptyList())
    private val entriesFlow: StateFlow<List<HermesThemePackSpec>> = entries.asStateFlow()

    // Defer installed_specs JSON decode and per-wallpaper File.length() stats until first access.
    private fun ensureLoaded(): List<InstalledThemeEntry> {
        if (!loaded) {
            synchronized(loadLock) {
                if (!loaded) {
                    val decoded = loadInstalledEntries()
                    entryRecords.value = decoded
                    entries.value = decoded.map { it.spec }
                    loaded = true
                }
            }
        }
        return entryRecords.value
    }

    val installedEntries: StateFlow<List<InstalledThemeEntry>>
        get() {
            ensureLoaded()
            return entryRecordsFlow
        }

    val installed: StateFlow<List<HermesThemePackSpec>>
        get() {
            ensureLoaded()
            return entriesFlow
        }

    fun selectEntry(entry: InstalledThemeEntry): Boolean = preferences.useAppearance(entry.applyTo(preferences.config))

    fun select(pack: HermesThemePackSpec): Boolean {
        val current = ensureLoaded()
        val matched = pack.installedKey?.let { key -> current.firstOrNull { it.key == key } }
        return preferences.useAppearance(matched?.applyTo(preferences.config) ?: pack)
    }

    fun installEntries(additions: List<InstalledThemeEntry>): Boolean {
        if (additions.isEmpty()) return false
        val current = ensureLoaded()
        val normalized =
            runCatching {
                additions.map { entry ->
                    val manifest = readThemeManifest(entry.spec.toManifestJson(includePhoto = true).toString())
                    val cleanSpec = decodeThemeManifest(manifest, local = true).forInstallation(entry.scope)
                    entry.copy(spec = cleanSpec)
                }
            }.getOrNull() ?: return false
        val updated = mergeEntries(current, normalized)
        val selection = normalized.first().applyTo(preferences.config)
        if (updated == current && selection == preferences.config) return true
        val changes = PreferenceChanges()
        if (updated != current) stageInstalled(changes, updated)
        if (selection != preferences.config) preferences.stageTransfer(changes, selection)
        return synchronized(preferences.storage) { changes.save() }
    }

    fun install(packs: List<HermesThemePackSpec>): Boolean =
        installEntries(
            packs.map {
                InstalledThemeEntry(
                    spec = it,
                    scope = ThemeApplyScope.FullPack,
                    origin = ThemeOrigin(ThemeOriginKind.LocalPack),
                )
            },
        )

    fun removeInstalled(key: String): Boolean {
        val current = ensureLoaded()
        val remaining = current.filterNot { it.key == key }
        if (remaining.size == current.size) return false
        val changes = PreferenceChanges()
        stageInstalled(changes, remaining)
        if (preferences.config.installedKey == key) {
            preferences.stageTransfer(changes, preferences.config.withThemePack(HermesThemePack.Window))
        }
        return synchronized(preferences.storage) { changes.save() }
    }

    fun restoreInstalled(
        entry: InstalledThemeEntry,
        activeConfig: HermesThemePackSpec? = null,
    ): Boolean {
        val current = ensureLoaded()
        val normalized =
            runCatching {
                val manifest = readThemeManifest(entry.spec.toManifestJson(includePhoto = true).toString())
                entry.copy(spec = decodeThemeManifest(manifest, local = true).forInstallation(entry.scope))
            }.getOrNull() ?: return false
        val updated = mergeEntries(current, listOf(normalized))
        val targetConfig = activeConfig ?: preferences.config
        if (updated == current && targetConfig == preferences.config) return true
        val changes = PreferenceChanges()
        if (updated != current) stageInstalled(changes, updated)
        if (targetConfig != preferences.config) preferences.stageTransfer(changes, targetConfig)
        return synchronized(preferences.storage) { changes.save() }
    }

    private fun mergeEntries(
        current: List<InstalledThemeEntry>,
        additions: List<InstalledThemeEntry>,
    ): List<InstalledThemeEntry> {
        val byKey = LinkedHashMap<String, InstalledThemeEntry>()
        for (item in current) byKey[item.key] = item
        for (item in additions) byKey[item.key] = item
        return byKey.values.toList()
    }

    private fun stageInstalled(
        changes: PreferenceChanges,
        updated: List<InstalledThemeEntry>,
    ) {
        val serialized = JSONArray().apply { updated.forEach { put(it.toLocalJson()) } }.toString()
        val specs = updated.map { it.spec }
        changes.stage(preferences.storage, mapOf(KEY_INSTALLED to serialized)) {
            entryRecords.value = updated
            entries.value = specs
        }
    }

    private fun decodeInstalledEntry(obj: JSONObject): InstalledThemeEntry {
        val scope =
            if (obj.has("applyScope")) {
                requireNotNull(ThemeApplyScope.fromTokenKey(obj.opt("applyScope") as? String))
            } else {
                ThemeApplyScope.FullPack
            }
        val originKind =
            if (obj.has("originKind")) {
                requireNotNull(ThemeOriginKind.fromTokenKey(obj.opt("originKind") as? String))
            } else {
                ThemeOriginKind.LocalPack
            }
        val originDetail =
            (obj.opt("originDetail") as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 128 }
        val spec = preferences.localSpec(obj).forInstallation(scope)
        return InstalledThemeEntry(spec, scope, ThemeOrigin(originKind, originDetail))
    }

    internal fun hasCorruptInstalledManifest(): Boolean {
        val raw = preferences.storage.getString(KEY_INSTALLED, null) ?: return false
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return true
        for (index in 0 until array.length()) {
            val obj = runCatching { array.getJSONObject(index) }.getOrNull() ?: return true
            if (runCatching { decodeInstalledEntry(obj) }.isFailure) return true
        }
        return false
    }

    private fun loadInstalledEntries(): List<InstalledThemeEntry> {
        val raw = preferences.storage.getString(KEY_INSTALLED, null) ?: return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val byKey = LinkedHashMap<String, InstalledThemeEntry>()
        for (index in 0 until array.length()) {
            val obj = runCatching { array.getJSONObject(index) }.getOrNull() ?: continue
            val entry = runCatching { decodeInstalledEntry(obj) }.getOrNull() ?: continue
            byKey.putIfAbsent(entry.key, entry)
        }
        return byKey.values.toList()
    }

    fun applySyncedSkin(skin: CanonicalSkinDocument): Boolean {
        if (!skin.etag.isNullOrBlank() && skin.etag == preferences.config.skinEtag) return false
        return installEntries(
            listOf(
                InstalledThemeEntry(
                    spec = skin.toThemeSpec(),
                    scope = ThemeApplyScope.ColorOnly,
                    origin = ThemeOrigin(ThemeOriginKind.SyncedSkin, skin.etag),
                ),
            ),
        )
    }

    private companion object {
        const val KEY_INSTALLED = "installed_specs"
    }
}

val LocalHermesAppearance = compositionLocalOf { HermesThemePackSpec() }

val LocalHermesThemePreferences = staticCompositionLocalOf<HermesThemePreferences?> { null }

internal val LocalThemeLibrary = staticCompositionLocalOf<ThemeLibrary?> { null }
