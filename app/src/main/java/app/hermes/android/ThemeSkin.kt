package app.hermes.android

import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.toArgb
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.resolveHermesColorScheme
import app.hermes.android.designsystem.resolveHermesSemanticColors
import app.hermes.android.designsystem.withDarkBase
import org.json.JSONObject

internal const val MAX_SKIN_CUSTOM_CSS_BYTES = 32 * 1024

/** Upstream accent swatches from apps/shared/src/theme-presets.ts. */
enum class AccentSwatch(
    val id: String,
    val label: String,
    val lightHex: String,
    val darkHex: String,
) {
    MONO("mono", "单色", "#262626", "#E5E5E5"),
    GREEN("green", "翠绿", "#15803D", "#4ADE80"),
    CYAN("cyan", "青岚", "#0E7490", "#22D3EE"),
    NOUS("nous", "Nous 金", "#B45309", "#F59E0B"),
    VIOLET("violet", "紫罗兰", "#6D28D9", "#A78BFA"),
    PINK("pink", "绯红", "#BE185D", "#F472B6"),
    RED("red", "朱砂", "#B91C1C", "#F87171"),
    ORANGE("orange", "暖橙", "#C2410C", "#FB923C"),
    ;

    fun hex(isDark: Boolean): String = if (isDark) darkHex else lightHex

    companion object {
        fun fromId(id: String): AccentSwatch? = entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

@Immutable
sealed interface AccentSelection {
    data object ThemeDefault : AccentSelection

    data class Preset(
        val swatch: AccentSwatch,
    ) : AccentSelection

    data class Custom(
        val hex: String,
    ) : AccentSelection {
        init {
            require(hex.length == 7 && isValidHexRgb(hex)) { "Custom accent must be #RRGGBB: $hex" }
        }
    }

    fun encode(): String =
        when (this) {
            ThemeDefault -> "default"
            is Preset -> "preset:${swatch.id}"
            is Custom -> "custom:${hex.uppercase()}"
        }

    companion object {
        internal fun parseOrNull(raw: String?): AccentSelection? {
            if (raw == null) return null
            if (raw == "default") return ThemeDefault
            if (raw.startsWith("preset:")) {
                val id = raw.removePrefix("preset:")
                val swatch = AccentSwatch.entries.firstOrNull { it.id == id } ?: return null
                return Preset(swatch)
            }
            if (raw.startsWith("custom:")) {
                val hex = raw.removePrefix("custom:")
                if (hex.length != 7 || !isValidHexRgb(hex)) return null
                return Custom(hex.uppercase())
            }
            return null
        }

        fun decode(raw: String?): AccentSelection = parseOrNull(raw) ?: ThemeDefault
    }
}

/** The desktop skin token surface used for user-defined colors, YAML and VS Code imports. */
@Immutable
data class ThemeColorTokens(
    val bgPrimary: Int,
    val bgSecondary: Int,
    val bgTertiary: Int,
    val bgElevated: Int,
    val bgInput: Int,
    val bgCode: Int,
    val bgUserBubble: Int,
    val bgAssistantBubble: Int,
    val bgHover: Int,
    val bgSelected: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textMuted: Int,
    val textInverse: Int,
    val textCode: Int,
    val textLink: Int,
    val borderSubtle: Int,
    val borderDefault: Int,
    val borderStrong: Int,
    val borderFocus: Int,
    val accentPrimary: Int,
    val accentSecondary: Int,
    val accentSoft: Int,
    val accentOnPrimary: Int,
    val accentRing: Int,
    val statusSuccess: Int,
    val statusSuccessBg: Int,
    val statusWarning: Int,
    val statusWarningBg: Int,
    val statusError: Int,
    val statusErrorBg: Int,
    val statusInfo: Int,
    val statusInfoBg: Int,
    val syntaxKeyword: Int,
    val syntaxString: Int,
    val syntaxNumber: Int,
    val syntaxFunction: Int,
    val syntaxType: Int,
    val syntaxComment: Int,
    val statusBarBg: Int,
    val navBarBg: Int,
    val shadowColor: Int,
) {
    fun toTokenMap(): Map<String, String> =
        linkedMapOf(
            "bg_primary" to formatHexRgb(bgPrimary),
            "bg_secondary" to formatHexRgb(bgSecondary),
            "bg_tertiary" to formatHexRgb(bgTertiary),
            "bg_elevated" to formatHexRgb(bgElevated),
            "bg_input" to formatHexRgb(bgInput),
            "bg_code" to formatHexRgb(bgCode),
            "bg_user_bubble" to formatHexRgb(bgUserBubble),
            "bg_assistant_bubble" to formatHexRgb(bgAssistantBubble),
            "bg_hover" to formatHexRgb(bgHover),
            "bg_selected" to formatHexRgb(bgSelected),
            "text_primary" to formatHexRgb(textPrimary),
            "text_secondary" to formatHexRgb(textSecondary),
            "text_muted" to formatHexRgb(textMuted),
            "text_inverse" to formatHexRgb(textInverse),
            "text_code" to formatHexRgb(textCode),
            "text_link" to formatHexRgb(textLink),
            "border_subtle" to formatHexRgb(borderSubtle),
            "border_default" to formatHexRgb(borderDefault),
            "border_strong" to formatHexRgb(borderStrong),
            "border_focus" to formatHexRgb(borderFocus),
            "accent_primary" to formatHexRgb(accentPrimary),
            "accent_secondary" to formatHexRgb(accentSecondary),
            "accent_soft" to formatHexRgb(accentSoft),
            "accent_on_primary" to formatHexRgb(accentOnPrimary),
            "accent_ring" to formatHexRgb(accentRing),
            "status_success" to formatHexRgb(statusSuccess),
            "status_success_bg" to formatHexRgb(statusSuccessBg),
            "status_warning" to formatHexRgb(statusWarning),
            "status_warning_bg" to formatHexRgb(statusWarningBg),
            "status_error" to formatHexRgb(statusError),
            "status_error_bg" to formatHexRgb(statusErrorBg),
            "status_info" to formatHexRgb(statusInfo),
            "status_info_bg" to formatHexRgb(statusInfoBg),
            "syntax_keyword" to formatHexRgb(syntaxKeyword),
            "syntax_string" to formatHexRgb(syntaxString),
            "syntax_number" to formatHexRgb(syntaxNumber),
            "syntax_function" to formatHexRgb(syntaxFunction),
            "syntax_type" to formatHexRgb(syntaxType),
            "syntax_comment" to formatHexRgb(syntaxComment),
            "status_bar_bg" to formatHexRgb(statusBarBg),
            "nav_bar_bg" to formatHexRgb(navBarBg),
            "shadow_color" to formatHexRgb(shadowColor),
        )

    fun toJson(): JSONObject =
        JSONObject().also { obj ->
            for ((k, v) in toTokenMap()) obj.put(k, v)
        }

    fun toColorScheme(isDark: Boolean): ColorScheme =
        if (isDark) {
            darkColorScheme(
                primary = accentPrimary.toComposeColor(),
                onPrimary = accentOnPrimary.toComposeColor(),
                primaryContainer = accentSoft.toComposeColor(),
                onPrimaryContainer = textPrimary.toComposeColor(),
                secondary = accentSecondary.toComposeColor(),
                onSecondary = bestOnColor(accentSecondary).toComposeColor(),
                secondaryContainer = bgTertiary.toComposeColor(),
                onSecondaryContainer = textPrimary.toComposeColor(),
                tertiary = statusInfo.toComposeColor(),
                onTertiary = bestOnColor(statusInfo).toComposeColor(),
                background = bgPrimary.toComposeColor(),
                onBackground = textPrimary.toComposeColor(),
                surface = bgPrimary.toComposeColor(),
                onSurface = textPrimary.toComposeColor(),
                surfaceVariant = bgSecondary.toComposeColor(),
                onSurfaceVariant = textSecondary.toComposeColor(),
                surfaceContainerLowest = bgPrimary.toComposeColor(),
                surfaceContainerLow = bgSecondary.toComposeColor(),
                surfaceContainer = bgElevated.toComposeColor(),
                surfaceContainerHigh = bgTertiary.toComposeColor(),
                surfaceContainerHighest = bgHover.toComposeColor(),
                outline = borderDefault.toComposeColor(),
                outlineVariant = borderSubtle.toComposeColor(),
                error = statusError.toComposeColor(),
                onError = bestOnColor(statusError).toComposeColor(),
                errorContainer = statusErrorBg.toComposeColor(),
                onErrorContainer = ensureContrast(statusError, statusErrorBg, 4.5).toComposeColor(),
            )
        } else {
            lightColorScheme(
                primary = accentPrimary.toComposeColor(),
                onPrimary = accentOnPrimary.toComposeColor(),
                primaryContainer = accentSoft.toComposeColor(),
                onPrimaryContainer = textPrimary.toComposeColor(),
                secondary = accentSecondary.toComposeColor(),
                onSecondary = bestOnColor(accentSecondary).toComposeColor(),
                secondaryContainer = bgTertiary.toComposeColor(),
                onSecondaryContainer = textPrimary.toComposeColor(),
                tertiary = statusInfo.toComposeColor(),
                onTertiary = bestOnColor(statusInfo).toComposeColor(),
                background = bgPrimary.toComposeColor(),
                onBackground = textPrimary.toComposeColor(),
                surface = bgPrimary.toComposeColor(),
                onSurface = textPrimary.toComposeColor(),
                surfaceVariant = bgSecondary.toComposeColor(),
                onSurfaceVariant = textSecondary.toComposeColor(),
                surfaceContainerLowest = bgElevated.toComposeColor(),
                surfaceContainerLow = bgPrimary.toComposeColor(),
                surfaceContainer = bgSecondary.toComposeColor(),
                surfaceContainerHigh = bgTertiary.toComposeColor(),
                surfaceContainerHighest = bgHover.toComposeColor(),
                outline = borderDefault.toComposeColor(),
                outlineVariant = borderSubtle.toComposeColor(),
                error = statusError.toComposeColor(),
                onError = bestOnColor(statusError).toComposeColor(),
                errorContainer = statusErrorBg.toComposeColor(),
                onErrorContainer = ensureContrast(statusError, statusErrorBg, 4.5).toComposeColor(),
            )
        }

    companion object {
        val CANONICAL_KEYS: List<String> =
            listOf(
                "bg_primary",
                "bg_secondary",
                "bg_tertiary",
                "bg_elevated",
                "bg_input",
                "bg_code",
                "bg_user_bubble",
                "bg_assistant_bubble",
                "bg_hover",
                "bg_selected",
                "text_primary",
                "text_secondary",
                "text_muted",
                "text_inverse",
                "text_code",
                "text_link",
                "border_subtle",
                "border_default",
                "border_strong",
                "border_focus",
                "accent_primary",
                "accent_secondary",
                "accent_soft",
                "accent_on_primary",
                "accent_ring",
                "status_success",
                "status_success_bg",
                "status_warning",
                "status_warning_bg",
                "status_error",
                "status_error_bg",
                "status_info",
                "status_info_bg",
                "syntax_keyword",
                "syntax_string",
                "syntax_number",
                "syntax_function",
                "syntax_type",
                "syntax_comment",
                "status_bar_bg",
                "nav_bar_bg",
                "shadow_color",
            )

        fun fromMap(
            map: Map<String, String>,
            fallback: ThemeColorTokens,
        ): ThemeColorTokens {
            fun pick(
                key: String,
                default: Int,
            ): Int = map[key]?.let { parseHexArgb(it) } ?: default

            return ThemeColorTokens(
                bgPrimary = pick("bg_primary", fallback.bgPrimary),
                bgSecondary = pick("bg_secondary", fallback.bgSecondary),
                bgTertiary = pick("bg_tertiary", fallback.bgTertiary),
                bgElevated = pick("bg_elevated", fallback.bgElevated),
                bgInput = pick("bg_input", fallback.bgInput),
                bgCode = pick("bg_code", fallback.bgCode),
                bgUserBubble = pick("bg_user_bubble", fallback.bgUserBubble),
                bgAssistantBubble = pick("bg_assistant_bubble", fallback.bgAssistantBubble),
                bgHover = pick("bg_hover", fallback.bgHover),
                bgSelected = pick("bg_selected", fallback.bgSelected),
                textPrimary = pick("text_primary", fallback.textPrimary),
                textSecondary = pick("text_secondary", fallback.textSecondary),
                textMuted = pick("text_muted", fallback.textMuted),
                textInverse = pick("text_inverse", fallback.textInverse),
                textCode = pick("text_code", fallback.textCode),
                textLink = pick("text_link", fallback.textLink),
                borderSubtle = pick("border_subtle", fallback.borderSubtle),
                borderDefault = pick("border_default", fallback.borderDefault),
                borderStrong = pick("border_strong", fallback.borderStrong),
                borderFocus = pick("border_focus", fallback.borderFocus),
                accentPrimary = pick("accent_primary", fallback.accentPrimary),
                accentSecondary = pick("accent_secondary", fallback.accentSecondary),
                accentSoft = pick("accent_soft", fallback.accentSoft),
                accentOnPrimary = pick("accent_on_primary", fallback.accentOnPrimary),
                accentRing = pick("accent_ring", fallback.accentRing),
                statusSuccess = pick("status_success", fallback.statusSuccess),
                statusSuccessBg = pick("status_success_bg", fallback.statusSuccessBg),
                statusWarning = pick("status_warning", fallback.statusWarning),
                statusWarningBg = pick("status_warning_bg", fallback.statusWarningBg),
                statusError = pick("status_error", fallback.statusError),
                statusErrorBg = pick("status_error_bg", fallback.statusErrorBg),
                statusInfo = pick("status_info", fallback.statusInfo),
                statusInfoBg = pick("status_info_bg", fallback.statusInfoBg),
                syntaxKeyword = pick("syntax_keyword", fallback.syntaxKeyword),
                syntaxString = pick("syntax_string", fallback.syntaxString),
                syntaxNumber = pick("syntax_number", fallback.syntaxNumber),
                syntaxFunction = pick("syntax_function", fallback.syntaxFunction),
                syntaxType = pick("syntax_type", fallback.syntaxType),
                syntaxComment = pick("syntax_comment", fallback.syntaxComment),
                statusBarBg = pick("status_bar_bg", fallback.statusBarBg),
                navBarBg = pick("nav_bar_bg", fallback.navBarBg),
                shadowColor = pick("shadow_color", fallback.shadowColor),
            )
        }

        fun fromJson(
            obj: JSONObject,
            fallback: ThemeColorTokens,
        ): ThemeColorTokens {
            val map = linkedMapOf<String, String>()
            for (key in CANONICAL_KEYS) {
                val raw = obj.optString(key, "")
                if (raw.isNotEmpty()) map[key] = raw
            }
            return fromMap(map, fallback)
        }
    }
}

/** Constructs a full 42-token set from concise curated seed colors, guaranteeing contrast. */
internal fun deriveThemeTokens(
    isDark: Boolean,
    bg: Int,
    surface: Int,
    elevated: Int,
    text: Int,
    textMuted: Int,
    border: Int,
    accent: Int,
    secondary: Int,
    success: Int = if (isDark) 0xFF4ADE80.toInt() else 0xFF15803D.toInt(),
    warning: Int = if (isDark) 0xFFFBBF24.toInt() else 0xFFB45309.toInt(),
    error: Int = if (isDark) 0xFFF87171.toInt() else 0xFFDC2626.toInt(),
    info: Int = if (isDark) 0xFF60A5FA.toInt() else 0xFF2563EB.toInt(),
    syntaxKeyword: Int = accent,
    syntaxString: Int = success,
    syntaxNumber: Int = warning,
    syntaxFunction: Int = info,
    syntaxType: Int = secondary,
    syntaxComment: Int = textMuted,
): ThemeColorTokens {
    val accentSoft = compositeOverOpaque(accent, bg, if (isDark) 0.22 else 0.13)
    val userBubble = compositeOverOpaque(accent, bg, if (isDark) 0.26 else 0.14)
    val hover = compositeOverOpaque(text, surface, if (isDark) 0.08 else 0.05)
    val selected = compositeOverOpaque(accent, surface, if (isDark) 0.24 else 0.14)
    val subtleBorder = compositeOverOpaque(border, bg, 0.55)
    val strongBorder = compositeOverOpaque(text, border, if (isDark) 0.25 else 0.20)
    val codeBg = compositeOverOpaque(text, bg, if (isDark) 0.06 else 0.04)
    val safeText = ensureContrast(text, bg, 7.0)
    val safeSecondary = ensureContrast(compositeOverOpaque(text, bg, 0.72), bg, 4.5)
    val safeMuted = ensureContrast(textMuted, bg, 3.0)
    val safeLink = ensureContrast(accent, bg, 4.5)

    return ThemeColorTokens(
        bgPrimary = bg,
        bgSecondary = surface,
        bgTertiary = compositeOverOpaque(text, surface, if (isDark) 0.05 else 0.03),
        bgElevated = elevated,
        bgInput = elevated,
        bgCode = codeBg,
        bgUserBubble = userBubble,
        bgAssistantBubble = surface,
        bgHover = hover,
        bgSelected = selected,
        textPrimary = safeText,
        textSecondary = safeSecondary,
        textMuted = safeMuted,
        textInverse = bestOnColor(safeText),
        textCode = ensureContrast(safeText, codeBg, 4.5),
        textLink = safeLink,
        borderSubtle = subtleBorder,
        borderDefault = border,
        borderStrong = strongBorder,
        borderFocus = accent,
        accentPrimary = accent,
        accentSecondary = secondary,
        accentSoft = accentSoft,
        accentOnPrimary = bestOnColor(accent),
        accentRing = accent,
        statusSuccess = success,
        statusSuccessBg = compositeOverOpaque(success, bg, if (isDark) 0.20 else 0.12),
        statusWarning = warning,
        statusWarningBg = compositeOverOpaque(warning, bg, if (isDark) 0.20 else 0.12),
        statusError = error,
        statusErrorBg = compositeOverOpaque(error, bg, if (isDark) 0.22 else 0.12),
        statusInfo = info,
        statusInfoBg = compositeOverOpaque(info, bg, if (isDark) 0.20 else 0.12),
        syntaxKeyword = ensureContrast(syntaxKeyword, codeBg, 3.5),
        syntaxString = ensureContrast(syntaxString, codeBg, 3.5),
        syntaxNumber = ensureContrast(syntaxNumber, codeBg, 3.5),
        syntaxFunction = ensureContrast(syntaxFunction, codeBg, 3.5),
        syntaxType = ensureContrast(syntaxType, codeBg, 3.5),
        syntaxComment = ensureContrast(syntaxComment, codeBg, 3.0),
        statusBarBg = bg,
        navBarBg = surface,
        shadowColor = if (isDark) 0xFF000000.toInt() else 0xFF1F2430.toInt(),
    )
}

/** Desktop colors are derived from the four official mobile palettes. */
internal fun HermesThemePack.skin(
    isDark: Boolean,
    context: Context? = null,
): ThemeColorTokens = resolveHermesColorScheme(context, this, isDark).asSkin(isDark)

private fun ColorScheme.asSkin(isDark: Boolean): ThemeColorTokens {
    val semantic = resolveHermesSemanticColors(this, isDark)
    return deriveThemeTokens(
        isDark = isDark,
        bg = surface.toArgb(),
        surface = surfaceContainer.toArgb(),
        elevated = surfaceContainerHigh.toArgb(),
        text = onSurface.toArgb(),
        textMuted = onSurfaceVariant.toArgb(),
        border = outline.toArgb(),
        accent = primary.toArgb(),
        secondary = secondary.toArgb(),
        success = semantic.success.toArgb(),
        warning = semantic.warning.toArgb(),
        error = error.toArgb(),
        info = semantic.info.toArgb(),
        syntaxKeyword = semantic.codeSyntax.keyword.toArgb(),
        syntaxString = semantic.codeSyntax.string.toArgb(),
        syntaxNumber = semantic.codeSyntax.number.toArgb(),
        syntaxType = semantic.codeSyntax.type.toArgb(),
        syntaxComment = semantic.codeSyntax.comment.toArgb(),
    ).copy(
        accentOnPrimary = onPrimary.toArgb(),
        accentSoft = primaryContainer.toArgb(),
        bgUserBubble = primaryContainer.toArgb(),
        bgCode = semantic.codeSyntax.container.toArgb(),
    )
}

private fun HermesThemePackSpec.customizedTokens(
    isDark: Boolean,
    context: Context?,
): ThemeColorTokens {
    val custom = if (isDark) customDark else customLight
    return retintTheme(
        custom ?: themePack.skin(isDark, context),
        accent,
        isDark = isDark,
        tintBackground = tintBackground,
    )
}

internal fun HermesThemePackSpec.resolveTokens(
    isDark: Boolean,
    context: Context? = null,
): ThemeColorTokens {
    val tokens = customizedTokens(isDark, context)
    if (!isDark || darkBase == HermesDarkBase.Standard) return tokens
    val scheme = tokens.toColorScheme(true).withDarkBase(darkBase)
    return tokens.copy(
        bgPrimary = scheme.surface.toArgb(),
        bgSecondary = scheme.surfaceContainerLow.toArgb(),
        bgElevated = scheme.surfaceContainer.toArgb(),
        bgTertiary = scheme.surfaceContainerHigh.toArgb(),
        bgHover = scheme.surfaceContainerHighest.toArgb(),
        bgAssistantBubble = scheme.surfaceContainerLow.toArgb(),
        statusBarBg = scheme.surface.toArgb(),
        navBarBg = scheme.surfaceContainerLow.toArgb(),
    )
}

internal fun HermesThemePackSpec.resolveColorScheme(
    isDark: Boolean,
    context: Context? = null,
): ColorScheme {
    val custom = if (isDark) customDark else customLight
    if (custom == null && accent == AccentSelection.ThemeDefault) {
        return resolveHermesColorScheme(context, themePack, isDark, darkBase)
    }
    val scheme = customizedTokens(isDark, context).toColorScheme(isDark)
    return if (isDark) scheme.withDarkBase(darkBase) else scheme
}

/** Color-only imports keep the reader's local wallpaper, font and accessibility choices. */
internal fun HermesThemePackSpec.colorsOn(base: HermesThemePackSpec): HermesThemePackSpec =
    base.copy(
        themePack = themePack,
        themeMode = themeMode,
        name = name,
        source = source,
        skinEtag = skinEtag,
        customLight = customLight,
        customDark = customDark,
        accent = accent,
        tintBackground = tintBackground,
        installedKey = null,
    )

/** Canonical color-only projection stripped of device-local reading, motion and wallpaper preferences. */
internal fun HermesThemePackSpec.asColorOnlyPack(): HermesThemePackSpec = colorsOn(HermesThemePackSpec())

/**
 * Canonical upstream Hermes YAML Skin (`$HERMES_HOME/skins/<name>.yaml`, `gateway.ready`/`skin.changed`, `skin_etag`).
 */
@Immutable
internal data class CanonicalSkinDocument(
    val name: String,
    val etag: String?,
    val brandingTitle: String? = null,
    val spinnerStyle: String? = null,
    val lightColors: Map<String, String> = emptyMap(),
    val darkColors: Map<String, String> = emptyMap(),
    val customCss: String? = null,
) {
    init {
        if (customCss != null) {
            require(customCss.encodeToByteArray().size <= MAX_SKIN_CUSTOM_CSS_BYTES) {
                "Skin custom_css exceeds 32 KiB limit"
            }
        }
    }

    fun toThemeSpec(): HermesThemePackSpec {
        val light = lightColors.takeIf { it.isNotEmpty() }?.let { ThemeColorTokens.fromMap(it, HermesThemePack.Window.skin(false)) }
        val dark = darkColors.takeIf { it.isNotEmpty() }?.let { ThemeColorTokens.fromMap(it, HermesThemePack.Window.skin(true)) }
        require(light != null || dark != null) { "未找到 Hermes 皮肤颜色" }
        return HermesThemePackSpec(
            name = brandingTitle?.takeIf { it.isNotBlank() } ?: name,
            themeMode =
                when {
                    light == null -> HermesThemeMode.Dark
                    dark == null -> HermesThemeMode.Light
                    else -> HermesThemeMode.System
                },
            customLight = light,
            customDark = dark,
            source = "canonical-skin",
            skinEtag = etag,
        )
    }

    fun toCanonicalYaml(): String =
        buildString {
            appendLine("name: \"$name\"")
            if (!etag.isNullOrBlank()) appendLine("skin_etag: \"$etag\"")
            if (!brandingTitle.isNullOrBlank()) {
                appendLine("branding:")
                appendLine("  title: \"$brandingTitle\"")
            }
            if (!spinnerStyle.isNullOrBlank()) appendLine("spinner: \"$spinnerStyle\"")
            if (lightColors.isNotEmpty()) {
                appendLine("light_colors:")
                for (key in ThemeColorTokens.CANONICAL_KEYS) {
                    lightColors[key]?.let { appendLine("  $key: \"$it\"") }
                }
            }
            if (darkColors.isNotEmpty()) {
                appendLine("dark_colors:")
                for (key in ThemeColorTokens.CANONICAL_KEYS) {
                    darkColors[key]?.let { appendLine("  $key: \"$it\"") }
                }
            }
            if (!customCss.isNullOrEmpty()) {
                appendLine("custom_css: |")
                for (line in customCss.lines()) appendLine("  $line")
            }
        }

    companion object {
        /** Parses upstream canonical YAML skin subset (`name`, `skin_etag`, `branding`, `spinner`, `light_colors`, `dark_colors`, `custom_css`). */
        fun parseYaml(
            yaml: String,
            etagOverride: String? = null,
        ): CanonicalSkinDocument {
            var name = "custom-skin"
            var etag = etagOverride
            var brandingTitle: String? = null
            var spinner: String? = null
            val light = linkedMapOf<String, String>()
            val dark = linkedMapOf<String, String>()
            val cssLines = mutableListOf<String>()
            var section = ""
            var inCssBlock = false

            for (rawLine in yaml.lines()) {
                if (inCssBlock) {
                    if (rawLine.startsWith("  ") || rawLine.isEmpty()) {
                        cssLines.add(rawLine.removePrefix("  "))
                        continue
                    } else {
                        inCssBlock = false
                    }
                }
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val indent = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                if (indent == 0) {
                    section = ""
                    val colon = trimmed.indexOf(':')
                    if (colon <= 0) continue
                    val key = trimmed.substring(0, colon).trim()
                    val value = unquoteYamlScalar(trimmed.substring(colon + 1))
                    when (key) {
                        "name" -> if (value.isNotEmpty()) name = value
                        "skin_etag", "etag" -> if (etag == null && value.isNotEmpty()) etag = value
                        "spinner" -> if (value.isNotEmpty()) spinner = value
                        "branding" -> section = "branding"
                        "light_colors" -> section = "light_colors"
                        "dark_colors" -> section = "dark_colors"
                        "custom_css" -> {
                            if (value == "|" || value == ">") {
                                inCssBlock = true
                            } else if (value.isNotEmpty()) {
                                cssLines.add(value)
                            }
                        }
                    }
                } else {
                    val colon = trimmed.indexOf(':')
                    if (colon <= 0) continue
                    val key = trimmed.substring(0, colon).trim()
                    val value = unquoteYamlScalar(trimmed.substring(colon + 1))
                    when (section) {
                        "branding" -> if (key == "title" && value.isNotEmpty()) brandingTitle = value
                        "light_colors" -> if (key in ThemeColorTokens.CANONICAL_KEYS && isValidHexRgb(value)) light[key] = value.uppercase()
                        "dark_colors" -> if (key in ThemeColorTokens.CANONICAL_KEYS && isValidHexRgb(value)) dark[key] = value.uppercase()
                    }
                }
            }
            val css = cssLines.joinToString("\n").takeIf { it.isNotEmpty() }
            return CanonicalSkinDocument(
                name = name,
                etag = etag,
                brandingTitle = brandingTitle,
                spinnerStyle = spinner,
                lightColors = light,
                darkColors = dark,
                customCss = css,
            )
        }
    }
}

private fun unquoteYamlScalar(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.length >= 2 &&
        ((trimmed.startsWith('"') && trimmed.endsWith('"')) || (trimmed.startsWith('\'') && trimmed.endsWith('\'')))
    ) {
        return trimmed.substring(1, trimmed.length - 1)
    }
    return trimmed
}
