package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/** Fresh installs share one palette on all supported Android versions. */
enum class HermesColorSource(
    val label: String,
    val description: String,
) {
    INDIGO("青屿", "湖蓝与青碧渐变，半透明悬浮导航"),
    WARM_PAPER("Hermes 暖纸", "柔和米白与陶土橙阅读配色"),
    DYNAMIC("跟随壁纸", "按系统壁纸自动生成配色"),
}

/** Light / dark appearance override selectable in Appearance settings. */
enum class HermesThemeMode(
    val label: String,
) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
    ;

    fun resolveDark(systemDark: Boolean): Boolean =
        when (this) {
            SYSTEM -> systemDark
            LIGHT -> false
            DARK -> true
        }
}

@Immutable
data class HermesAppearanceConfig(
    val colorSource: HermesColorSource = HermesColorSource.INDIGO,
    val themeMode: HermesThemeMode = HermesThemeMode.SYSTEM,
    val reduceMotion: Boolean = false,
    val reading: ReadingStyle = ReadingStyle(),
) {
    fun effectiveColorSource(sdkInt: Int = Build.VERSION.SDK_INT): HermesColorSource =
        if (colorSource == HermesColorSource.DYNAMIC && !supportsDynamicColor(sdkInt)) HermesColorSource.INDIGO else colorSource

    fun resolveDarkTheme(systemDark: Boolean): Boolean = themeMode.resolveDark(systemDark)

    fun summary(sdkInt: Int = Build.VERSION.SDK_INT): String =
        "${effectiveColorSource(sdkInt).label} · ${themeMode.label}" + if (reduceMotion) " · 减少动态效果" else ""

    companion object {
        fun supportsDynamicColor(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.S
    }
}

/**
 * Persisted app-wide appearance preferences stored independently of Dashboard sign-in
 * so Login, Settings, and Chat share one cohesive M3 Expressive theme.
 */
class HermesThemePreferences(
    private val prefs: SharedPreferences,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) {
    var config by mutableStateOf(loadConfig())
        private set

    var favorite by mutableStateOf(loadFavorite())
        private set

    private fun loadFavorite(): HermesAppearanceConfig? =
        runCatching {
            val raw = prefs.getString(KEY_FAVORITE, null) ?: return@runCatching null
            val value = decodeAppearance(raw, local = true).config
            value.copy(colorSource = value.effectiveColorSource(sdkInt))
        }.getOrNull()

    internal fun saveFavorite(): Boolean {
        val current = config
        if (!prefs.commitOrRestore(mapOf(KEY_FAVORITE to current.manifest(local = true).toString()))) return false
        favorite = current
        return true
    }

    internal fun useAppearance(value: HermesAppearanceConfig): Boolean {
        val next = value.copy(colorSource = value.effectiveColorSource(sdkInt))
        if (config == next) return true
        val changes = PreferenceChanges()
        stageTransfer(changes, next)
        return changes.save()
    }

    val colorSource: HermesColorSource
        get() = config.colorSource

    val effectiveColorSource: HermesColorSource
        get() = config.effectiveColorSource(sdkInt)

    val themeMode: HermesThemeMode
        get() = config.themeMode

    val supportsDynamicColor: Boolean
        get() = HermesAppearanceConfig.supportsDynamicColor(sdkInt)

    fun resolveDarkTheme(systemDark: Boolean): Boolean = config.resolveDarkTheme(systemDark)

    fun summary(): String = config.summary(sdkInt)

    fun setColorSource(source: HermesColorSource) {
        update(colorSource = source)
    }

    fun setThemeMode(mode: HermesThemeMode) {
        update(themeMode = mode)
    }

    fun update(
        colorSource: HermesColorSource = config.colorSource,
        themeMode: HermesThemeMode = config.themeMode,
        reduceMotion: Boolean = config.reduceMotion,
    ) {
        useAppearance(config.copy(colorSource = colorSource, themeMode = themeMode, reduceMotion = reduceMotion))
    }

    internal fun stageTransfer(
        changes: PreferenceChanges,
        next: HermesAppearanceConfig,
    ) {
        changes.stage(
            prefs,
            mapOf(
                KEY_COLOR_SOURCE to next.colorSource.name,
                KEY_THEME_MODE to next.themeMode.name,
                KEY_REDUCE_MOTION to next.reduceMotion,
                KEY_READING to next.reading.encode(local = true).toString(),
            ),
        ) { config = next }
    }

    private fun loadConfig(): HermesAppearanceConfig {
        val rawSource = prefs.getString(KEY_COLOR_SOURCE, null)
        val source = HermesColorSource.entries.firstOrNull { it.name == rawSource } ?: HermesColorSource.INDIGO
        val effectiveSource = HermesAppearanceConfig(source).effectiveColorSource(sdkInt)
        val rawMode = prefs.getString(KEY_THEME_MODE, null)
        val parsedMode = HermesThemeMode.entries.firstOrNull { it.name == rawMode } ?: HermesThemeMode.SYSTEM
        val reading =
            runCatching {
                val raw = prefs.getString(KEY_READING, null) ?: return@runCatching ReadingStyle()
                ReadingStyle.decode(StrictJsonReader(raw, maxDepth = 2, maxKeys = 16).read() as org.json.JSONObject, local = true)
            }.getOrDefault(ReadingStyle())
        return HermesAppearanceConfig(effectiveSource, parsedMode, prefs.all[KEY_REDUCE_MOTION] == true, reading)
    }

    companion object {
        const val PREFS_NAME = "mo_theme_prefs"
        internal const val KEY_COLOR_SOURCE = "color_source"
        internal const val KEY_THEME_MODE = "theme_mode"
        internal const val KEY_REDUCE_MOTION = "reduce_motion"
        private const val KEY_READING = "reading_style"
        private const val KEY_FAVORITE = "favorite_appearance"

        fun create(context: Context): HermesThemePreferences =
            HermesThemePreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}

val LocalHermesAppearance = compositionLocalOf { HermesAppearanceConfig() }

internal val LocalReduceMotion = compositionLocalOf { false }

val LocalHermesThemePreferences = staticCompositionLocalOf<HermesThemePreferences?> { null }

@Composable
fun rememberHermesThemePreferences(prefs: SharedPreferences): HermesThemePreferences = remember(prefs) { HermesThemePreferences(prefs) }
