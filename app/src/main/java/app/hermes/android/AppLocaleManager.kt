package app.hermes.android

import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Official Hermes Android per-app locales aligned with upstream `apps/desktop/src/i18n` & `web/src/i18n`,
 * backed by Android 14+ (API 34+) native [LocaleManager] with zero process-restart loops.
 */
internal enum class HermesLocale(
    val bcp47Tag: String,
    val nativeName: String,
    val englishName: String,
    val isRtl: Boolean = false,
) {
    SYSTEM("", "跟随系统", "System default", isRtl = false),
    ZH_CN("zh-CN", "简体中文", "Chinese (Simplified)", isRtl = false),
    EN("en", "English", "English", isRtl = false),
    JA("ja", "日本語", "Japanese", isRtl = false),
    KO("ko", "한국어", "Korean", isRtl = false),
    DE("de", "Deutsch", "German", isRtl = false),
    FR("fr", "Français", "French", isRtl = false),
    ES("es", "Español", "Spanish", isRtl = false),
    PT_BR("pt-BR", "Português (Brasil)", "Portuguese (Brazil)", isRtl = false),
    AR("ar", "العربية", "Arabic", isRtl = true),
    ;

    fun toJavaLocale(): Locale? = if (bcp47Tag.isEmpty()) null else Locale.forLanguageTag(bcp47Tag)

    companion object {
        val explicitLocales: List<HermesLocale> = entries.filter { it != SYSTEM }
    }
}

private val rtlLanguageCodes: Set<String> =
    setOf("ar", "dv", "fa", "he", "iw", "ps", "sd", "ug", "ur", "yi")

/**
 * Pure JVM + Android RTL detector so unit tests and runtime Compose layouts agree identically.
 */
internal fun isRtlLocale(locale: Locale): Boolean {
    val lang = locale.language.lowercase(Locale.ROOT)
    if (lang in rtlLanguageCodes) return true
    val display = locale.getDisplayName(locale)
    if (display.isNotEmpty()) {
        val dir = Character.getDirectionality(display[0])
        if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
            dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
        ) {
            return true
        }
    }
    return false
}

internal fun resolveHermesLocale(rawTag: String?): HermesLocale {
    val cleaned = rawTag?.trim()?.replace('_', '-')?.takeIf { it.isNotEmpty() } ?: return HermesLocale.SYSTEM
    val lower = cleaned.lowercase(Locale.ROOT)
    if (lower == "system" || lower == "auto" || lower == "default") return HermesLocale.SYSTEM
    HermesLocale.explicitLocales.firstOrNull { it.bcp47Tag.equals(cleaned, ignoreCase = true) }?.let { return it }
    val primary = lower.substringBefore('-')
    return when (primary) {
        "zh" -> HermesLocale.ZH_CN
        "en" -> HermesLocale.EN
        "ja" -> HermesLocale.JA
        "ko" -> HermesLocale.KO
        "de" -> HermesLocale.DE
        "fr" -> HermesLocale.FR
        "es" -> HermesLocale.ES
        "pt" -> HermesLocale.PT_BR
        "ar" -> HermesLocale.AR
        else -> HermesLocale.EN
    }
}

internal fun resolveEffectiveLocale(
    selected: HermesLocale,
    systemLocales: List<Locale>,
): HermesLocale {
    if (selected != HermesLocale.SYSTEM) return selected
    for (candidate in systemLocales) {
        val tag = candidate.toLanguageTag()
        if (tag.isBlank() || tag == "und") continue
        val primary = candidate.language.lowercase(Locale.ROOT)
        val matched =
            when (primary) {
                "zh" -> HermesLocale.ZH_CN
                "en" -> HermesLocale.EN
                "ja" -> HermesLocale.JA
                "ko" -> HermesLocale.KO
                "de" -> HermesLocale.DE
                "fr" -> HermesLocale.FR
                "es" -> HermesLocale.ES
                "pt" -> HermesLocale.PT_BR
                "ar" -> HermesLocale.AR
                else -> null
            }
        if (matched != null) return matched
    }
    return HermesLocale.EN
}

internal fun resolveLayoutDirection(
    selected: HermesLocale,
    systemLocales: List<Locale>,
): LayoutDirection {
    val effective = resolveEffectiveLocale(selected, systemLocales)
    if (effective.isRtl) return LayoutDirection.Rtl
    if (selected == HermesLocale.SYSTEM) {
        val primarySystem = systemLocales.firstOrNull()
        if (primarySystem != null && isRtlLocale(primarySystem)) {
            return LayoutDirection.Rtl
        }
    }
    return LayoutDirection.Ltr
}

@Immutable
internal data class LocaleApplyResult(
    val selected: HermesLocale,
    val effective: HermesLocale,
    val layoutDirection: LayoutDirection,
    val appliedToSystem: Boolean,
)

internal interface SystemLocaleBridge {
    /**
     * Returns OS per-app locale tags:
     * - `null` when [LocaleManager] is unavailable (caller may fall back to persisted preference);
     * - `emptyList()` when OS explicitly has no per-app override ("System default");
     * - non-empty list when OS has an explicit per-app override.
     */
    fun getApplicationLocaleTags(): List<String>?

    fun setApplicationLocaleTags(tags: List<String>): Boolean

    fun getSystemLocales(): List<Locale>
}

internal interface LocalePreferenceStore {
    fun readSelectedTag(): String?

    fun writeSelectedTag(tag: String?): Boolean
}

/**
 * Native Android 14+ (API 34+) per-app language bridge using [LocaleManager].
 * Changing [LocaleManager.setApplicationLocales] dispatches configuration updates natively
 * without restarting the app process.
 */
internal class Android14SystemLocaleBridge(
    context: Context,
) : SystemLocaleBridge {
    private val appContext = context.applicationContext
    private val localeManager: LocaleManager? = appContext.getSystemService(LocaleManager::class.java)

    override fun getApplicationLocaleTags(): List<String>? {
        val manager = localeManager ?: return null
        val list = manager.applicationLocales
        return buildList {
            for (i in 0 until list.size()) {
                val tag = list[i]?.toLanguageTag()?.trim()
                if (!tag.isNullOrEmpty() && tag != "und") add(tag)
            }
        }
    }

    override fun setApplicationLocaleTags(tags: List<String>): Boolean {
        val manager = localeManager ?: return false
        val cleaned = tags.map(String::trim).filter(String::isNotEmpty)
        val localeList =
            if (cleaned.isEmpty()) {
                LocaleList.getEmptyLocaleList()
            } else {
                LocaleList.forLanguageTags(cleaned.joinToString(","))
            }
        manager.applicationLocales = localeList
        return true
    }

    override fun getSystemLocales(): List<Locale> {
        val list = localeManager?.systemLocales ?: runCatching { LocaleList.getDefault() }.getOrNull()
        return buildList {
            if (list != null) {
                for (i in 0 until list.size()) {
                    list[i]?.let(::add)
                }
            }
            if (isEmpty()) add(Locale.getDefault())
        }
    }
}

internal class SharedPreferencesLocaleStore(
    private val prefs: SharedPreferences,
) : LocalePreferenceStore {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    override fun readSelectedTag(): String? = prefs.getString(KEY_LOCALE_TAG, null)

    override fun writeSelectedTag(tag: String?): Boolean =
        synchronized(prefs) {
            val editor = prefs.edit()
            if (tag.isNullOrBlank()) {
                editor.remove(KEY_LOCALE_TAG)
            } else {
                editor.putString(KEY_LOCALE_TAG, tag.trim())
            }
            editor.commit()
        }

    companion object {
        private const val PREFS_NAME = "hermes_app_locale"
        private const val KEY_LOCALE_TAG = "selected_bcp47"
    }
}

internal class AppLocaleManager(
    private val bridge: SystemLocaleBridge,
    private val store: LocalePreferenceStore,
) {
    constructor(context: Context) : this(
        bridge = Android14SystemLocaleBridge(context),
        store = SharedPreferencesLocaleStore(context),
    )

    private val lock = Any()
    private val _currentSelection = MutableStateFlow(readInitialSelection())
    val currentSelection: StateFlow<HermesLocale> = _currentSelection.asStateFlow()

    private val _effectiveLocale =
        MutableStateFlow(resolveEffectiveLocale(_currentSelection.value, bridge.getSystemLocales()))
    val effectiveLocale: StateFlow<HermesLocale> = _effectiveLocale.asStateFlow()

    private val _layoutDirection =
        MutableStateFlow(resolveLayoutDirection(_currentSelection.value, bridge.getSystemLocales()))
    val layoutDirection: StateFlow<LayoutDirection> = _layoutDirection.asStateFlow()

    private val _isRtl = MutableStateFlow(_layoutDirection.value == LayoutDirection.Rtl)
    val isRtl: StateFlow<Boolean> = _isRtl.asStateFlow()

    private fun writeSelectedTagIfChanged(target: String?) {
        val normalized = target?.trim()?.ifEmpty { null }
        val existing = store.readSelectedTag()?.ifBlank { null }
        if (existing != normalized) {
            store.writeSelectedTag(normalized)
        }
    }

    private fun readInitialSelection(): HermesLocale {
        val osTags = bridge.getApplicationLocaleTags()
        return when {
            osTags == null -> resolveHermesLocale(store.readSelectedTag())
            osTags.isEmpty() -> {
                writeSelectedTagIfChanged(null)
                HermesLocale.SYSTEM
            }
            else -> {
                val resolved = resolveHermesLocale(osTags.first())
                writeSelectedTagIfChanged(resolved.bcp47Tag)
                resolved
            }
        }
    }

    /**
     * Applies [locale] via Android 14+ native [LocaleManager] and persists the selection.
     * Passing [HermesLocale.SYSTEM] clears the per-app override cleanly.
     */
    fun selectLocale(locale: HermesLocale): LocaleApplyResult =
        synchronized(lock) {
            val tags = if (locale == HermesLocale.SYSTEM) emptyList() else listOf(locale.bcp47Tag)
            val applied = bridge.setApplicationLocaleTags(tags)
            store.writeSelectedTag(locale.bcp47Tag.ifEmpty { null })
            val systemLocales = bridge.getSystemLocales()
            val effective = resolveEffectiveLocale(locale, systemLocales)
            val direction = resolveLayoutDirection(locale, systemLocales)
            _currentSelection.value = locale
            _effectiveLocale.value = effective
            _layoutDirection.value = direction
            _isRtl.value = direction == LayoutDirection.Rtl
            val result =
                LocaleApplyResult(
                    selected = locale,
                    effective = effective,
                    layoutDirection = direction,
                    appliedToSystem = applied,
                )
            result
        }.also {
            GuideNotice.refreshActiveLocale()
        }

    /**
     * Reconciles in-app state when the user changes Hermes's language from Android 14 System Settings
     * ("Settings -> System -> Languages -> App Languages") or changes the OS system language.
     */
    fun syncFromSystem(): HermesLocale =
        synchronized(lock) {
            val osTags = bridge.getApplicationLocaleTags()
            val resolvedSelection =
                when {
                    osTags == null -> resolveHermesLocale(store.readSelectedTag())
                    osTags.isEmpty() -> HermesLocale.SYSTEM
                    else -> resolveHermesLocale(osTags.first())
                }
            if (osTags != null) {
                writeSelectedTagIfChanged(resolvedSelection.bcp47Tag)
            }
            val systemLocales = bridge.getSystemLocales()
            val effective = resolveEffectiveLocale(resolvedSelection, systemLocales)
            val direction = resolveLayoutDirection(resolvedSelection, systemLocales)
            _currentSelection.value = resolvedSelection
            _effectiveLocale.value = effective
            _layoutDirection.value = direction
            _isRtl.value = direction == LayoutDirection.Rtl
            effective
        }.also {
            GuideNotice.refreshActiveLocale()
        }

    fun systemLocales(): List<Locale> = bridge.getSystemLocales()

    /** Standard BCP-47 `Accept-Language` value for gateway `i18n.catalog` & API calls. */
    fun acceptLanguageHeader(): String = formatAcceptLanguageHeader(_effectiveLocale.value)
}

internal val LocalHermesLocale = compositionLocalOf { HermesLocale.ZH_CN }

/** Single-locale pinned [Context] for XML resource lookup (keeps [LocalContext] intact for Activities/launchers). */
internal val LocalLocalizedContext = compositionLocalOf<Context?> { null }

/**
 * Returns the exact single-element [Locale] used to pin XML resource lookup so partial translations
 * (`ja`, `ko`, `de`, `fr`, `es`, `pt-BR`) fall back strictly to default English `values/` rather
 * than trailing OS locales such as `zh-CN` or `ar`.
 */
internal fun HermesLocale.pinnedResourceLocale(): Locale =
    when (this) {
        HermesLocale.ZH_CN -> Locale.forLanguageTag("zh-Hans-CN")
        else -> toJavaLocale() ?: Locale.ENGLISH
    }

/**
 * Returns a configuration [Context] pinned to a single-element [LocaleList] via [pinnedResourceLocale]
 * (or the resolved primary system locale when [locale] is [HermesLocale.SYSTEM]) so trailing OS
 * secondary locales never bleed into fallback strings.
 */
internal fun Context.forHermesLocale(locale: HermesLocale): Context {
    val target =
        if (locale == HermesLocale.SYSTEM) {
            val locales = resources.configuration?.locales
            val primary =
                if (locales != null && !locales.isEmpty) {
                    locales.get(0) ?: Locale.ENGLISH
                } else {
                    Locale.getDefault() ?: Locale.ENGLISH
                }
            val mapped = resolveHermesLocale(primary.toLanguageTag())
            if (mapped == HermesLocale.SYSTEM) primary else mapped.pinnedResourceLocale()
        } else {
            locale.pinnedResourceLocale()
        }
    val config = Configuration(resources.configuration)
    config.setLocales(LocaleList(target))
    config.setLayoutDirection(target)
    @Suppress("DEPRECATION")
    if (config.locale == null) {
        config.locale = target
    }
    return createConfigurationContext(config)
}

/** Standard BCP-47 `Accept-Language` value derived from [locale] for gateway HTTP calls. */
internal fun formatAcceptLanguageHeader(locale: HermesLocale): String {
    val primary = locale.bcp47Tag.ifEmpty { HermesLocale.EN.bcp47Tag }
    return if (primary.equals("en", ignoreCase = true)) {
        "en"
    } else {
        "$primary,en;q=0.8"
    }
}

internal fun Context.readEffectiveHermesLocale(): HermesLocale {
    val bridge = Android14SystemLocaleBridge(applicationContext)
    val osTags = bridge.getApplicationLocaleTags()
    val selected =
        when {
            osTags == null -> resolveHermesLocale(SharedPreferencesLocaleStore(applicationContext).readSelectedTag())
            osTags.isEmpty() -> HermesLocale.SYSTEM
            else -> resolveHermesLocale(osTags.first())
        }
    return resolveEffectiveLocale(selected, bridge.getSystemLocales())
}

internal fun Context.readAcceptLanguageHeader(): String = formatAcceptLanguageHeader(readEffectiveHermesLocale())

internal fun defaultAcceptLanguageHeader(context: Context?): String? {
    if (context == null) return null
    return runCatching { context.readAcceptLanguageHeader() }.getOrDefault("en")
}

internal fun Context.currentHermesResources(): Resources = forHermesLocale(readEffectiveHermesLocale()).resources

/**
 * Provides [LocalHermesLocale], single-locale pinned [LocalLocalizedContext], pinned
 * [LocalResources] (for native `stringResource`/`pluralStringResource`), and native Compose
 * [LocalLayoutDirection] so Arabic (`ar`) mirrors layouts while Activities keep raw [LocalContext].
 */
@Composable
internal fun ProvideHermesLocaleLayoutDirection(
    effectiveLocale: HermesLocale,
    layoutDirection: LayoutDirection = if (effectiveLocale.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
    content: @Composable () -> Unit,
) {
    val baseContext = LocalContext.current
    val currentConfig = LocalConfiguration.current
    val localizedContext =
        remember(baseContext, effectiveLocale, currentConfig) {
            baseContext.forHermesLocale(effectiveLocale)
        }
    CompositionLocalProvider(
        LocalHermesLocale provides effectiveLocale,
        LocalLocalizedContext provides localizedContext,
        LocalResources provides localizedContext.resources,
        LocalLayoutDirection provides layoutDirection,
        content = content,
    )
}

/**
 * Locale/direction provider for standalone Activities that call `setContent` outside `MainActivity`.
 */
@Composable
internal fun ProvideActivityHermesLocale(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val currentConfig = LocalConfiguration.current
    val manager = remember(context.applicationContext) { AppLocaleManager(context.applicationContext) }
    LaunchedEffect(manager, currentConfig) {
        manager.syncFromSystem()
    }
    val effectiveLocale by manager.effectiveLocale.collectAsState()
    val layoutDirection by manager.layoutDirection.collectAsState()
    ProvideHermesLocaleLayoutDirection(
        effectiveLocale = effectiveLocale,
        layoutDirection = layoutDirection,
        content = content,
    )
}
