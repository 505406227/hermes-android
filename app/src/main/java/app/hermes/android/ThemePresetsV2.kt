package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal const val THEME_PACK_V2_FORMAT = "hermes-theme-pack"
internal const val THEME_PACK_V2_VERSION = 2
internal const val MAX_SKIN_CUSTOM_CSS_BYTES = 32 * 1024
internal const val MAX_THEME_V2_MANIFEST_BYTES = 64 * 1024
internal const val MAX_THEME_V2_WALLPAPER_BYTES = 6 * 1024 * 1024
internal const val MAX_THEME_V2_ARCHIVE_BYTES = MAX_THEME_V2_WALLPAPER_BYTES + MAX_THEME_V2_MANIFEST_BYTES + 16 * 1024

private const val THEME_V2_MANIFEST_ENTRY = "theme-v2.json"
private const val THEME_V2_WALLPAPER_ENTRY = "wallpaper.jpg"

/**
 * Upstream v1.0.8 8 built-in accent swatches (`apps/shared/src/theme-presets.ts`).
 */
internal enum class AccentSwatch(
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
internal sealed interface AccentSelection {
    data object ThemeDefault : AccentSelection

    data class Preset(
        val swatch: AccentSwatch,
    ) : AccentSelection

    data class Custom(
        val hex: String,
    ) : AccentSelection {
        init {
            require(isValidHexRgb(hex)) { "Custom accent must be #RRGGBB: $hex" }
        }
    }

    fun encode(): String =
        when (this) {
            ThemeDefault -> "default"
            is Preset -> "preset:${swatch.id}"
            is Custom -> "custom:${hex.uppercase()}"
        }

    companion object {
        fun decode(raw: String?): AccentSelection {
            if (raw.isNullOrBlank() || raw == "default") return ThemeDefault
            if (raw.startsWith("preset:")) {
                val swatch = AccentSwatch.fromId(raw.removePrefix("preset:")) ?: return ThemeDefault
                return Preset(swatch)
            }
            if (raw.startsWith("custom:")) {
                val hex = raw.removePrefix("custom:").trim().uppercase()
                return if (isValidHexRgb(hex)) Custom(hex) else ThemeDefault
            }
            AccentSwatch.fromId(raw)?.let { return Preset(it) }
            if (isValidHexRgb(raw)) return Custom(raw.trim().uppercase())
            return ThemeDefault
        }
    }
}

internal enum class BubbleShapePreset(
    val id: String,
    val label: String,
    val cornerRadius: Dp,
    val tailCornerRadius: Dp,
) {
    ROUNDED("rounded", "圆润", 20.dp, 6.dp),
    SOFT("soft", "柔和", 14.dp, 4.dp),
    SHARP("sharp", "利落", 6.dp, 2.dp),
    PILL("pill", "胶囊", 24.dp, 10.dp),
    ;

    companion object {
        fun fromId(id: String?): BubbleShapePreset = entries.firstOrNull { it.id == id } ?: ROUNDED
    }
}

internal enum class DensityPreset(
    val id: String,
    val label: String,
    val messageSpacing: Dp,
    val horizontalPadding: Dp,
    val bubbleVerticalPadding: Dp,
) {
    COMPACT("compact", "紧凑", 6.dp, 12.dp, 8.dp),
    COMFORTABLE("comfortable", "舒适", 12.dp, 16.dp, 11.dp),
    SPACIOUS("spacious", "宽松", 18.dp, 20.dp, 14.dp),
    ;

    companion object {
        fun fromId(id: String?): DensityPreset = entries.firstOrNull { it.id == id } ?: COMFORTABLE
    }
}

internal enum class LayoutPreset(
    val id: String,
    val label: String,
    val description: String,
) {
    FOCUSED("focused", "正文优先", "宽阅读区，低干扰顶部栏"),
    BALANCED("balanced", "标准均衡", "会话、参数条与正文平衡展示"),
    POWER("power", "专业高密", "展示更多状态胶囊、模型与工具信息"),
    ;

    companion object {
        fun fromId(id: String?): LayoutPreset = entries.firstOrNull { it.id == id } ?: FOCUSED
    }
}

internal enum class FontFamilyPreset(
    val id: String,
    val label: String,
) {
    SYSTEM("system", "系统无衬线"),
    SERIF("serif", "阅读衬线"),
    MONO("mono", "等宽字体"),
    ;

    companion object {
        fun fromId(id: String?): FontFamilyPreset = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

internal enum class FontScalePreset(
    val id: String,
    val label: String,
    val multiplier: Float,
) {
    SMALL("small", "偏小", 0.92f),
    DEFAULT("default", "标准", 1.0f),
    LARGE("large", "偏大", 1.12f),
    EXTRA_LARGE("xlarge", "特大", 1.25f),
    ;

    companion object {
        fun fromId(id: String?): FontScalePreset = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/**
 * Canonical 42-key Hermes skin color token surface (`SKIN_COLOR_TOKENS`).
 *
 * Stored as opaque ARGB ints so color math, WCAG checks, YAML skin sync, and VS Code imports
 * run identically on pure JVM tests and Android devices.
 */
@Immutable
internal data class ThemeColorTokens(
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

@Immutable
internal data class BuiltInThemePreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val upstreamId: String?,
    val light: ThemeColorTokens,
    val dark: ThemeColorTokens,
)

/**
 * Curated Theme Engine v2 preset catalog:
 * Mobile defaults (`window_light`, `forest`) + ALL 11 upstream Hermes v1.0.8 shared presets + Desktop `classic`.
 */
internal object ThemePresetCatalog {
    val windowLight =
        BuiltInThemePreset(
            id = "window_light",
            name = "窗光",
            subtitle = "钴蓝、暖白与一束金色",
            upstreamId = null,
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFF8F9FC.toInt(),
                    surface = 0xFFF0F3FA.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF161C2C.toInt(),
                    textMuted = 0xFF5D6780.toInt(),
                    border = 0xFFD6DCEB.toInt(),
                    accent = 0xFF2B59C3.toInt(),
                    secondary = 0xFFC58B2B.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF101420.toInt(),
                    surface = 0xFF171D2D.toInt(),
                    elevated = 0xFF1E263A.toInt(),
                    text = 0xFFEEF2FC.toInt(),
                    textMuted = 0xFF97A3C2.toInt(),
                    border = 0xFF2C354E.toInt(),
                    accent = 0xFF7FA6FF.toInt(),
                    secondary = 0xFFE8B95B.toInt(),
                ),
        )

    val forest =
        BuiltInThemePreset(
            id = "forest",
            name = "森林",
            subtitle = "林间松绿与暖雾纸面",
            upstreamId = null,
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFF5F8F4.toInt(),
                    surface = 0xFFEBF1E8.toInt(),
                    elevated = 0xFFFCFDFB.toInt(),
                    text = 0xFF18241B.toInt(),
                    textMuted = 0xFF526658.toInt(),
                    border = 0xFFCFDCD0.toInt(),
                    accent = 0xFF236B43.toInt(),
                    secondary = 0xFF7A5C38.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF101913.toInt(),
                    surface = 0xFF17231B.toInt(),
                    elevated = 0xFF1F2E24.toInt(),
                    text = 0xFFEAF3EC.toInt(),
                    textMuted = 0xFF91A897.toInt(),
                    border = 0xFF2A3D30.toInt(),
                    accent = 0xFF5CC988.toInt(),
                    secondary = 0xFFD4A86A.toInt(),
                ),
        )

    val github =
        BuiltInThemePreset(
            id = "github",
            name = "GitHub",
            subtitle = "清爽工程对比与清晰代码层次",
            upstreamId = "github",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFFFFFFF.toInt(),
                    surface = 0xFFF6F8FA.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF1F2328.toInt(),
                    textMuted = 0xFF59636E.toInt(),
                    border = 0xFFD1D9E0.toInt(),
                    accent = 0xFF0969DA.toInt(),
                    secondary = 0xFF8250DF.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF0D1117.toInt(),
                    surface = 0xFF161B22.toInt(),
                    elevated = 0xFF21262D.toInt(),
                    text = 0xFFE6EDF3.toInt(),
                    textMuted = 0xFF8B949E.toInt(),
                    border = 0xFF30363D.toInt(),
                    accent = 0xFF58A6FF.toInt(),
                    secondary = 0xFFD2A8FF.toInt(),
                ),
        )

    val nous =
        BuiltInThemePreset(
            id = "nous",
            name = "Nous",
            subtitle = "官方暖琥珀与深炭经典主题",
            upstreamId = "nous",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFFBF8F3.toInt(),
                    surface = 0xFFF3ECE1.toInt(),
                    elevated = 0xFFFFFDF9.toInt(),
                    text = 0xFF1E1A16.toInt(),
                    textMuted = 0xFF6A5E52.toInt(),
                    border = 0xFFE1D6C5.toInt(),
                    accent = 0xFFB85A18.toInt(),
                    secondary = 0xFF7D6652.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF141210.toInt(),
                    surface = 0xFF1E1B18.toInt(),
                    elevated = 0xFF28231E.toInt(),
                    text = 0xFFF5EFE6.toInt(),
                    textMuted = 0xFFA79A8B.toInt(),
                    border = 0xFF39322B.toInt(),
                    accent = 0xFFF5A34C.toInt(),
                    secondary = 0xFFD4B596.toInt(),
                ),
        )

    val catppuccin =
        BuiltInThemePreset(
            id = "catppuccin",
            name = "Catppuccin",
            subtitle = "Latte 浅柔与 Mocha 柔紫深色",
            upstreamId = "catppuccin",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFEFF1F5.toInt(),
                    surface = 0xFFE6E9EF.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF4C4F69.toInt(),
                    textMuted = 0xFF6C6F85.toInt(),
                    border = 0xFFCCD0DA.toInt(),
                    accent = 0xFF8839EF.toInt(),
                    secondary = 0xFF1E66F5.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF1E1E2E.toInt(),
                    surface = 0xFF181825.toInt(),
                    elevated = 0xFF313244.toInt(),
                    text = 0xFFCDD6F4.toInt(),
                    textMuted = 0xFFA6ADC8.toInt(),
                    border = 0xFF45475A.toInt(),
                    accent = 0xFFCBA6F7.toInt(),
                    secondary = 0xFF89B4FA.toInt(),
                ),
        )

    val everforest =
        BuiltInThemePreset(
            id = "everforest",
            name = "Everforest",
            subtitle = "柔和草木绿与低疲劳阅读对比",
            upstreamId = "everforest",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFFDF6E3.toInt(),
                    surface = 0xFFF4F0D9.toInt(),
                    elevated = 0xFFFFFBEF.toInt(),
                    text = 0xFF5C6A72.toInt(),
                    textMuted = 0xFF829181.toInt(),
                    border = 0xFFDDCFA8.toInt(),
                    accent = 0xFF6B9230.toInt(),
                    secondary = 0xFF35A77C.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF272E33.toInt(),
                    surface = 0xFF2E383C.toInt(),
                    elevated = 0xFF374145.toInt(),
                    text = 0xFFD3C6AA.toInt(),
                    textMuted = 0xFF9DA9A0.toInt(),
                    border = 0xFF495156.toInt(),
                    accent = 0xFFA7C080.toInt(),
                    secondary = 0xFF83C092.toInt(),
                ),
        )

    val solarized =
        BuiltInThemePreset(
            id = "solarized",
            name = "Solarized",
            subtitle = "经典高精度科学色彩对比",
            upstreamId = "solarized",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFFDF6E3.toInt(),
                    surface = 0xFFEEE8D5.toInt(),
                    elevated = 0xFFFFFBF0.toInt(),
                    text = 0xFF073642.toInt(),
                    textMuted = 0xFF586E75.toInt(),
                    border = 0xFFD5CEB8.toInt(),
                    accent = 0xFF268BD2.toInt(),
                    secondary = 0xFF2AA198.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF002B36.toInt(),
                    surface = 0xFF073642.toInt(),
                    elevated = 0xFF0E4452.toInt(),
                    text = 0xFFEEE8D5.toInt(),
                    textMuted = 0xFF93A1A1.toInt(),
                    border = 0xFF1F4E5A.toInt(),
                    accent = 0xFF2AA198.toInt(),
                    secondary = 0xFF268BD2.toInt(),
                ),
        )

    val nousAlt =
        BuiltInThemePreset(
            id = "nous-alt",
            name = "Nous Alt",
            subtitle = "高对比冷铜与玄黑双色变体",
            upstreamId = "nous-alt",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFF7F6F2.toInt(),
                    surface = 0xFFECEAE3.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF171717.toInt(),
                    textMuted = 0xFF5C5B57.toInt(),
                    border = 0xFFD8D5CC.toInt(),
                    accent = 0xFF0F766E.toInt(),
                    secondary = 0xFFB45309.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF111214.toInt(),
                    surface = 0xFF191B1F.toInt(),
                    elevated = 0xFF23262C.toInt(),
                    text = 0xFFF2F1EC.toInt(),
                    textMuted = 0xFF9A9CA3.toInt(),
                    border = 0xFF32363F.toInt(),
                    accent = 0xFF2DD4BF.toInt(),
                    secondary = 0xFFF59E0B.toInt(),
                ),
        )

    val midnight =
        BuiltInThemePreset(
            id = "midnight",
            name = "Midnight",
            subtitle = "午夜深蓝与冷月辉光",
            upstreamId = "midnight",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFF4F6FB.toInt(),
                    surface = 0xFFE9EDF7.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF141B2D.toInt(),
                    textMuted = 0xFF54607E.toInt(),
                    border = 0xFFCFD8EC.toInt(),
                    accent = 0xFF3B5BDB.toInt(),
                    secondary = 0xFF5C7CFA.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF090D1A.toInt(),
                    surface = 0xFF11172B.toInt(),
                    elevated = 0xFF1A223D.toInt(),
                    text = 0xFFE8EEFF.toInt(),
                    textMuted = 0xFF8E9CC2.toInt(),
                    border = 0xFF253154.toInt(),
                    accent = 0xFF748FFC.toInt(),
                    secondary = 0xFF66D9E8.toInt(),
                ),
        )

    val ember =
        BuiltInThemePreset(
            id = "ember",
            name = "Ember",
            subtitle = "余烬赤陶与炭火暖调",
            upstreamId = "ember",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFFDF6F3.toInt(),
                    surface = 0xFFF5E9E3.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF291813.toInt(),
                    textMuted = 0xFF72544A.toInt(),
                    border = 0xFFE5CFC5.toInt(),
                    accent = 0xFFC2410C.toInt(),
                    secondary = 0xFFBE123C.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF18110F.toInt(),
                    surface = 0xFF231916.toInt(),
                    elevated = 0xFF2F221E.toInt(),
                    text = 0xFFFBECE6.toInt(),
                    textMuted = 0xFFB8998F.toInt(),
                    border = 0xFF45322C.toInt(),
                    accent = 0xFFFB923C.toInt(),
                    secondary = 0xFFFB7185.toInt(),
                ),
        )

    val mono =
        BuiltInThemePreset(
            id = "mono",
            name = "Mono",
            subtitle = "极简黑白灰高对比阅读",
            upstreamId = "mono",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFFAFAFA.toInt(),
                    surface = 0xFFF0F0F0.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF141414.toInt(),
                    textMuted = 0xFF5C5C5C.toInt(),
                    border = 0xFFD4D4D4.toInt(),
                    accent = 0xFF1F1F1F.toInt(),
                    secondary = 0xFF525252.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF0E0E0E.toInt(),
                    surface = 0xFF171717.toInt(),
                    elevated = 0xFF222222.toInt(),
                    text = 0xFFF5F5F5.toInt(),
                    textMuted = 0xFFA3A3A3.toInt(),
                    border = 0xFF333333.toInt(),
                    accent = 0xFFE5E5E5.toInt(),
                    secondary = 0xFFA3A3A3.toInt(),
                ),
        )

    val cyberpunk =
        BuiltInThemePreset(
            id = "cyberpunk",
            name = "Cyberpunk",
            subtitle = "霓虹洋红、电青与暗夜基板",
            upstreamId = "cyberpunk",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFF8F5FF.toInt(),
                    surface = 0xFFEDE6FA.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF1F1435.toInt(),
                    textMuted = 0xFF614D85.toInt(),
                    border = 0xFFD7C8F2.toInt(),
                    accent = 0xFFC026D3.toInt(),
                    secondary = 0xFF0891B2.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF0D0A1A.toInt(),
                    surface = 0xFF16112B.toInt(),
                    elevated = 0xFF21193F.toInt(),
                    text = 0xFFF4ECFF.toInt(),
                    textMuted = 0xFFA593C7.toInt(),
                    border = 0xFF382966.toInt(),
                    accent = 0xFFF472B6.toInt(),
                    secondary = 0xFF22D3EE.toInt(),
                ),
        )

    val slate =
        BuiltInThemePreset(
            id = "slate",
            name = "Slate",
            subtitle = "冷石板灰与克制蓝灰层次",
            upstreamId = "slate",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFF8FAFC.toInt(),
                    surface = 0xFFF1F5F9.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF0F172A.toInt(),
                    textMuted = 0xFF475569.toInt(),
                    border = 0xFFCBD5E1.toInt(),
                    accent = 0xFF334155.toInt(),
                    secondary = 0xFF0284C7.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF0F172A.toInt(),
                    surface = 0xFF1E293B.toInt(),
                    elevated = 0xFF293548.toInt(),
                    text = 0xFFF1F5F9.toInt(),
                    textMuted = 0xFF94A3B8.toInt(),
                    border = 0xFF334155.toInt(),
                    accent = 0xFF93C5FD.toInt(),
                    secondary = 0xFF38BDF8.toInt(),
                ),
        )

    val classic =
        BuiltInThemePreset(
            id = "classic",
            name = "Classic",
            subtitle = "桌面经典中性阅读基调",
            upstreamId = "classic",
            light =
                deriveThemeTokens(
                    isDark = false,
                    bg = 0xFFFDFCFB.toInt(),
                    surface = 0xFFF3F1EE.toInt(),
                    elevated = 0xFFFFFFFF.toInt(),
                    text = 0xFF1C1917.toInt(),
                    textMuted = 0xFF57534E.toInt(),
                    border = 0xFFD6D3D1.toInt(),
                    accent = 0xFF2563EB.toInt(),
                    secondary = 0xFF57534E.toInt(),
                ),
            dark =
                deriveThemeTokens(
                    isDark = true,
                    bg = 0xFF1C1917.toInt(),
                    surface = 0xFF262320.toInt(),
                    elevated = 0xFF312D29.toInt(),
                    text = 0xFFF5F5F4.toInt(),
                    textMuted = 0xFFA8A29E.toInt(),
                    border = 0xFF44403C.toInt(),
                    accent = 0xFF60A5FA.toInt(),
                    secondary = 0xFFD6D3D1.toInt(),
                ),
        )

    val all: List<BuiltInThemePreset> =
        listOf(
            windowLight,
            forest,
            github,
            nous,
            catppuccin,
            everforest,
            solarized,
            nousAlt,
            midnight,
            ember,
            mono,
            cyberpunk,
            slate,
            classic,
        )

    fun byId(id: String): BuiltInThemePreset? = all.firstOrNull { it.id == id || it.upstreamId == id }
}

/**
 * Unified ThemePack v2 model (replaces legacy v1 format with a single declarative schema).
 */
@Immutable
internal data class ThemePackV2(
    val id: String,
    val name: String,
    val presetId: String = ThemePresetCatalog.windowLight.id,
    val themeMode: HermesThemeMode = HermesThemeMode.SYSTEM,
    val accent: AccentSelection = AccentSelection.ThemeDefault,
    val tintBackground: Boolean = true,
    val useDynamicColor: Boolean = false,
    val bubbleShape: BubbleShapePreset = BubbleShapePreset.ROUNDED,
    val density: DensityPreset = DensityPreset.COMFORTABLE,
    val layout: LayoutPreset = LayoutPreset.FOCUSED,
    val fontFamily: FontFamilyPreset = FontFamilyPreset.SYSTEM,
    val fontScale: FontScalePreset = FontScalePreset.DEFAULT,
    val reduceMotion: Boolean = false,
    val customLight: ThemeColorTokens? = null,
    val customDark: ThemeColorTokens? = null,
    val wallpaperSha256: String? = null,
    val source: String = "builtin",
    val skinEtag: String? = null,
) {
    fun resolveTokens(isDark: Boolean): ThemeColorTokens {
        val preset = ThemePresetCatalog.byId(presetId) ?: ThemePresetCatalog.windowLight
        val base =
            if (isDark) {
                customDark ?: preset.dark
            } else {
                customLight ?: preset.light
            }
        return retintTheme(base, accent, isDark = isDark, tintBackground = tintBackground)
    }

    fun resolveColorScheme(isDark: Boolean): ColorScheme = resolveTokens(isDark).toColorScheme(isDark)

    fun toManifestJson(): JSONObject =
        JSONObject().apply {
            put("format", THEME_PACK_V2_FORMAT)
            put("version", THEME_PACK_V2_VERSION)
            put("id", id)
            put("name", name)
            put("presetId", presetId)
            put("themeMode", themeMode.name)
            put("accent", accent.encode())
            put("tintBackground", tintBackground)
            put("useDynamicColor", useDynamicColor)
            put("bubbleShape", bubbleShape.id)
            put("density", density.id)
            put("layout", layout.id)
            put("fontFamily", fontFamily.id)
            put("fontScale", fontScale.id)
            put("reduceMotion", reduceMotion)
            put("source", source)
            if (wallpaperSha256 != null) put("wallpaperSha256", wallpaperSha256)
            if (skinEtag != null) put("skinEtag", skinEtag)
            if (customLight != null) put("lightColors", customLight.toJson())
            if (customDark != null) put("darkColors", customDark.toJson())
        }

    fun summary(): String =
        buildList {
            add(name)
            add(themeMode.label)
            if (accent is AccentSelection.Preset) add(accent.swatch.label)
            if (accent is AccentSelection.Custom) add(accent.hex)
            if (reduceMotion) add("减少动效")
        }.joinToString(" · ")
}

internal data class ThemePackV2Archive(
    val pack: ThemePackV2,
    val wallpaper: ByteArray?,
)

private val themePackV2AllowedKeys =
    setOf(
        "format",
        "version",
        "id",
        "name",
        "presetId",
        "themeMode",
        "accent",
        "tintBackground",
        "useDynamicColor",
        "bubbleShape",
        "density",
        "layout",
        "fontFamily",
        "fontScale",
        "reduceMotion",
        "source",
        "wallpaperSha256",
        "skinEtag",
        "lightColors",
        "darkColors",
    )

/**
 * Decodes a ThemePack v2 JSON manifest. Strictly rejects deprecated v1 packages (`version != 2`).
 */
internal fun decodeThemePackV2Json(
    rawJson: String,
    wallpaper: ByteArray? = null,
): ThemePackV2 {
    require(rawJson.length in 2..MAX_THEME_V2_MANIFEST_BYTES) { "主题配置体积超出限制" }
    val obj = StrictJsonReader(rawJson, maxDepth = 4, maxKeys = 64, maxItems = 0).read() as JSONObject
    require(obj.optString("format") == THEME_PACK_V2_FORMAT && obj.optInt("version", -1) == THEME_PACK_V2_VERSION) {
        "仅支持 ThemePack v2 格式（不再支持旧版 v1 主题包）"
    }
    require(obj.keys().asSequence().all { it in themePackV2AllowedKeys }) { "主题包包含未受支持的字段" }

    val id = obj.getString("id").trim().also { require(it.isNotEmpty() && it.length <= 128) }
    val name = obj.getString("name").trim().also { require(it.isNotEmpty() && it.length <= 128) }
    val presetId = obj.optString("presetId", ThemePresetCatalog.windowLight.id)
    val basePreset = ThemePresetCatalog.byId(presetId) ?: ThemePresetCatalog.windowLight
    val mode = HermesThemeMode.entries.firstOrNull { it.name == obj.optString("themeMode") } ?: HermesThemeMode.SYSTEM
    val accent = AccentSelection.decode(obj.optString("accent", "default"))
    val sha = obj.optString("wallpaperSha256", "").takeIf { it.isNotEmpty() }
    if (wallpaper != null) {
        require(sha != null && imageDigest(wallpaper) == sha) { "壁纸校验失败" }
    }
    val customLight = obj.optJSONObject("lightColors")?.let { ThemeColorTokens.fromJson(it, basePreset.light) }
    val customDark = obj.optJSONObject("darkColors")?.let { ThemeColorTokens.fromJson(it, basePreset.dark) }

    return ThemePackV2(
        id = id,
        name = name,
        presetId = basePreset.id,
        themeMode = mode,
        accent = accent,
        tintBackground = obj.optBoolean("tintBackground", true),
        useDynamicColor = obj.optBoolean("useDynamicColor", false),
        bubbleShape = BubbleShapePreset.fromId(obj.optString("bubbleShape", "rounded")),
        density = DensityPreset.fromId(obj.optString("density", "comfortable")),
        layout = LayoutPreset.fromId(obj.optString("layout", "focused")),
        fontFamily = FontFamilyPreset.fromId(obj.optString("fontFamily", "system")),
        fontScale = FontScalePreset.fromId(obj.optString("fontScale", "default")),
        reduceMotion = obj.optBoolean("reduceMotion", false),
        customLight = customLight,
        customDark = customDark,
        wallpaperSha256 = sha,
        source = obj.optString("source", "imported").take(64),
        skinEtag = obj.optString("skinEtag", "").takeIf { it.isNotEmpty() }?.take(128),
    )
}

internal fun writeThemePackV2Zip(
    pack: ThemePackV2,
    wallpaper: ByteArray? = null,
): ByteArray {
    val withDigest =
        if (wallpaper != null) {
            require(wallpaper.size in 1..MAX_THEME_V2_WALLPAPER_BYTES)
            pack.copy(wallpaperSha256 = imageDigest(wallpaper))
        } else {
            pack.copy(wallpaperSha256 = null)
        }
    val manifestBytes = withDigest.toManifestJson().toString(2).encodeToByteArray()
    require(manifestBytes.size <= MAX_THEME_V2_MANIFEST_BYTES)
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
        zip.putNextEntry(ZipEntry(THEME_V2_MANIFEST_ENTRY))
        zip.write(manifestBytes)
        zip.closeEntry()
        if (wallpaper != null) {
            zip.putNextEntry(ZipEntry(THEME_V2_WALLPAPER_ENTRY))
            zip.write(wallpaper)
            zip.closeEntry()
        }
    }
    return output.toByteArray().also { require(it.size <= MAX_THEME_V2_ARCHIVE_BYTES) }
}

internal fun readThemePackV2Zip(bytes: ByteArray): ThemePackV2Archive {
    require(bytes.size in 22..MAX_THEME_V2_ARCHIVE_BYTES) { "主题压缩包大小无效" }
    var manifestJson: String? = null
    var wallpaper: ByteArray? = null
    ZipInputStream(bytes.inputStream()).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            require(!entry.name.contains("..") && !entry.name.startsWith("/") && !entry.name.contains("\\")) {
                "非法压缩包路径"
            }
            when (entry.name) {
                THEME_V2_MANIFEST_ENTRY -> {
                    require(manifestJson == null)
                    manifestJson = zip.boundedBytes(MAX_THEME_V2_MANIFEST_BYTES).decodeToString(throwOnInvalidSequence = true)
                }
                THEME_V2_WALLPAPER_ENTRY -> {
                    require(wallpaper == null)
                    wallpaper = zip.boundedBytes(MAX_THEME_V2_WALLPAPER_BYTES).also { require(it.isNotEmpty()) }
                }
                else -> error("仅支持 ThemePack v2 内容，不支持条目：${entry.name}")
            }
            zip.closeEntry()
        }
    }
    val json = requireNotNull(manifestJson) { "缺少 ThemePack v2 清单" }
    val pack = decodeThemePackV2Json(json, wallpaper = wallpaper)
    if (pack.wallpaperSha256 != null) {
        require(wallpaper != null) { "主题包声明了壁纸但未包含壁纸文件" }
    }
    return ThemePackV2Archive(pack, wallpaper)
}

/**
 * One-time lossless migration from existing persisted [HermesAppearanceConfig] to [ThemePackV2].
 */
internal fun migrateLegacyAppearanceToV2(legacy: HermesAppearanceConfig): ThemePackV2 {
    val preset =
        when (legacy.colorSource) {
            HermesColorSource.INDIGO -> ThemePresetCatalog.windowLight
            HermesColorSource.WARM_PAPER -> ThemePresetCatalog.nous
            HermesColorSource.DYNAMIC -> ThemePresetCatalog.windowLight
        }
    return ThemePackV2(
        id = "migrated:${preset.id}",
        name = if (legacy.colorSource == HermesColorSource.DYNAMIC) "跟随壁纸" else preset.name,
        presetId = preset.id,
        themeMode = legacy.themeMode,
        useDynamicColor = legacy.colorSource == HermesColorSource.DYNAMIC,
        reduceMotion = legacy.reduceMotion,
        source = "migrated",
    )
}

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

    fun toThemePackV2(basePreset: BuiltInThemePreset = ThemePresetCatalog.nous): ThemePackV2 {
        val light = if (lightColors.isNotEmpty()) ThemeColorTokens.fromMap(lightColors, basePreset.light) else null
        val dark = if (darkColors.isNotEmpty()) ThemeColorTokens.fromMap(darkColors, basePreset.dark) else null
        return ThemePackV2(
            id = "skin:${name.lowercase().replace(Regex("[^a-z0-9._-]"), "-")}",
            name = brandingTitle?.takeIf { it.isNotBlank() } ?: name,
            presetId = basePreset.id,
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
    if (trimmed.length >= 2 && ((trimmed.startsWith('"') && trimmed.endsWith('"')) || (trimmed.startsWith('\'') && trimmed.endsWith('\'')))) {
        return trimmed.substring(1, trimmed.length - 1)
    }
    return trimmed
}

/**
 * Persistence store for ThemePack v2, installed custom/VS Code themes, and canonical skin ETag sync.
 */
internal class ThemeV2Store(
    private val prefs: SharedPreferences,
) {
    private val _active = MutableStateFlow(loadActive())
    val active: StateFlow<ThemePackV2> = _active.asStateFlow()

    private val _installed = MutableStateFlow(loadInstalled())
    val installed: StateFlow<List<ThemePackV2>> = _installed.asStateFlow()

    fun select(pack: ThemePackV2): Boolean {
        val raw = pack.toManifestJson().toString()
        val ok = prefs.edit().putString(KEY_ACTIVE, raw).commit()
        if (ok) _active.value = pack
        return ok
    }

    fun installOrUpdate(pack: ThemePackV2): Boolean {
        val updated = (_installed.value.filterNot { it.id == pack.id } + pack).takeLast(MAX_INSTALLED_THEMES)
        val arr = JSONArray()
        for (item in updated) arr.put(item.toManifestJson())
        val ok = prefs.edit().putString(KEY_INSTALLED, arr.toString()).commit()
        if (ok) _installed.value = updated
        return ok
    }

    fun removeInstalled(themeId: String): Boolean {
        val updated = _installed.value.filterNot { it.id == themeId }
        val arr = JSONArray()
        for (item in updated) arr.put(item.toManifestJson())
        val ok = prefs.edit().putString(KEY_INSTALLED, arr.toString()).commit()
        if (ok) {
            _installed.value = updated
            if (_active.value.id == themeId) {
                select(defaultThemePackV2())
            }
        }
        return ok
    }

    /** Applies an upstream canonical skin only when its `skin_etag` changed (or none was cached). */
    fun applySyncedSkin(skin: CanonicalSkinDocument): Boolean {
        if (!skin.etag.isNullOrBlank() && skin.etag == _active.value.skinEtag) return false
        val pack = skin.toThemePackV2()
        installOrUpdate(pack)
        return select(pack)
    }

    private fun loadActive(): ThemePackV2 {
        val raw = prefs.getString(KEY_ACTIVE, null) ?: return defaultThemePackV2()
        return runCatching { decodeThemePackV2Json(raw) }.getOrDefault(defaultThemePackV2())
    }

    private fun loadInstalled(): List<ThemePackV2> {
        val raw = prefs.getString(KEY_INSTALLED, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    runCatching { decodeThemePackV2Json(item.toString()) }.getOrNull()?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "mo_theme_v2_prefs"
        private const val KEY_ACTIVE = "active_theme_v2"
        private const val KEY_INSTALLED = "installed_themes_v2"
        private const val MAX_INSTALLED_THEMES = 48

        fun defaultThemePackV2(): ThemePackV2 =
            ThemePackV2(
                id = ThemePresetCatalog.windowLight.id,
                name = ThemePresetCatalog.windowLight.name,
                presetId = ThemePresetCatalog.windowLight.id,
                source = "builtin",
            )

        fun create(context: Context): ThemeV2Store =
            ThemeV2Store(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}
