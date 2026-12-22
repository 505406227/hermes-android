package app.hermes.android

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class Palette(
    val bg: Color,
    val ink: Color,
    val ink2: Color,
    val line: Color,
    val field: Color,
    val chip: Color,
    val accent: Color,
    val waitingInput: Color,
    val accentInk: Color,
    val bubble: Color,
    /** 内容面：卡片、代码块等比页面略亮（深色下略浅）的一层。 */
    val surface: Color = chip,
    /** 浮起面：输入框、弹层，配合阴影使用。 */
    val raised: Color = chip,
    /** 强调色的浅底：当前项、用户气泡、标签。 */
    val accentSoft: Color = bubble,
    /** 强调色的深色：渐变尾端、按下态。 */
    val accentDeep: Color = accent,
    val success: Color = ink2,
    val danger: Color = accent,
    /** 阴影着色，带一点暖色，比纯黑自然。 */
    val shadow: Color = Color.Black,
)

@Immutable
data class HermesSemanticColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val danger: Color,
    val onDanger: Color,
    val dangerContainer: Color,
    val onDangerContainer: Color,
    val waiting: Color,
    val onWaiting: Color,
    val waitingContainer: Color,
    val onWaitingContainer: Color,
)

@Immutable
data class HermesWindowAppearance(
    val isDark: Boolean,
    val backgroundColor: Color,
    val statusBarColor: Color,
    val navigationBarColor: Color,
    val lightStatusBars: Boolean,
    val lightNavigationBars: Boolean,
) {
    val backgroundArgb: Int get() = backgroundColor.toArgb()
    val statusBarArgb: Int get() = statusBarColor.toArgb()
    val navigationBarArgb: Int get() = navigationBarColor.toArgb()
}

val WarmPaperLightColorScheme: ColorScheme =
    lightColorScheme(
        primary = Color(0xFFC04D26),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFFDE2D5),
        onPrimaryContainer = Color(0xFF3B1406),
        inversePrimary = Color(0xFFF59670),
        secondary = Color(0xFF6F5B4E),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFF3E2D6),
        onSecondaryContainer = Color(0xFF271911),
        tertiary = Color(0xFF2768AA),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFD7E7FF),
        onTertiaryContainer = Color(0xFF001D38),
        background = Color(0xFFFBF8F3),
        onBackground = Color(0xFF1F1B16),
        surface = Color(0xFFFBF8F3),
        onSurface = Color(0xFF1F1B16),
        surfaceVariant = Color(0xFFEDE5DA),
        onSurfaceVariant = Color(0xFF645D54),
        surfaceTint = Color(0xFFC04D26),
        inverseSurface = Color(0xFF34302B),
        inverseOnSurface = Color(0xFFF7F1E9),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
        outline = Color(0xFF7E766B),
        outlineVariant = Color(0xFFDDD5C9),
        scrim = Color(0xFF000000),
        surfaceBright = Color(0xFFFFFBF7),
        surfaceDim = Color(0xFFDFD7CB),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF6F1E9),
        surfaceContainer = Color(0xFFF0EAE0),
        surfaceContainerHigh = Color(0xFFEAE3D7),
        surfaceContainerHighest = Color(0xFFE3DBCE),
    )

val WarmPaperDarkColorScheme: ColorScheme =
    darkColorScheme(
        primary = Color(0xFFF59670),
        onPrimary = Color(0xFF4A1806),
        primaryContainer = Color(0xFF5E2814),
        onPrimaryContainer = Color(0xFFFDE2D5),
        inversePrimary = Color(0xFFC04D26),
        secondary = Color(0xFFDEC2B1),
        onSecondary = Color(0xFF3E2D22),
        secondaryContainer = Color(0xFF4A392E),
        onSecondaryContainer = Color(0xFFF5E2D6),
        tertiary = Color(0xFF8BC2FF),
        onTertiary = Color(0xFF00325A),
        tertiaryContainer = Color(0xFF0F487D),
        onTertiaryContainer = Color(0xFFD7E7FF),
        background = Color(0xFF141210),
        onBackground = Color(0xFFEFEBE4),
        surface = Color(0xFF141210),
        onSurface = Color(0xFFEFEBE4),
        surfaceVariant = Color(0xFF3A352F),
        onSurfaceVariant = Color(0xFFAFA89E),
        surfaceTint = Color(0xFFF59670),
        inverseSurface = Color(0xFFEFEBE4),
        inverseOnSurface = Color(0xFF322E29),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
        outline = Color(0xFF968F85),
        outlineVariant = Color(0xFF3A352F),
        scrim = Color(0xFF000000),
        surfaceBright = Color(0xFF3B3630),
        surfaceDim = Color(0xFF141210),
        surfaceContainerLowest = Color(0xFF0F0D0B),
        surfaceContainerLow = Color(0xFF1C1916),
        surfaceContainer = Color(0xFF221F1B),
        surfaceContainerHigh = Color(0xFF2C2824),
        surfaceContainerHighest = Color(0xFF36312C),
    )

val WarmPaperLightSemanticColors: HermesSemanticColors =
    HermesSemanticColors(
        success = Color(0xFF1F7A54),
        onSuccess = Color(0xFFFFFFFF),
        successContainer = Color(0xFFD4F1E3),
        onSuccessContainer = Color(0xFF063824),
        warning = Color(0xFF8C5800),
        onWarning = Color(0xFFFFFFFF),
        warningContainer = Color(0xFFFFE9C2),
        onWarningContainer = Color(0xFF362100),
        danger = WarmPaperLightColorScheme.error,
        onDanger = WarmPaperLightColorScheme.onError,
        dangerContainer = WarmPaperLightColorScheme.errorContainer,
        onDangerContainer = WarmPaperLightColorScheme.onErrorContainer,
        waiting = Color(0xFF2768AA),
        onWaiting = Color(0xFFFFFFFF),
        waitingContainer = Color(0xFFD8E8FF),
        onWaitingContainer = Color(0xFF0A2E57),
    )

val WarmPaperDarkSemanticColors: HermesSemanticColors =
    HermesSemanticColors(
        success = Color(0xFF6DD5A7),
        onSuccess = Color(0xFF003824),
        successContainer = Color(0xFF124833),
        onSuccessContainer = Color(0xFFC8F5DF),
        warning = Color(0xFFF4BE5E),
        onWarning = Color(0xFF422A00),
        warningContainer = Color(0xFF4F3500),
        onWarningContainer = Color(0xFFFFE6BA),
        danger = WarmPaperDarkColorScheme.error,
        onDanger = WarmPaperDarkColorScheme.onError,
        dangerContainer = WarmPaperDarkColorScheme.errorContainer,
        onDangerContainer = WarmPaperDarkColorScheme.onErrorContainer,
        waiting = Color(0xFF7AB7FF),
        onWaiting = Color(0xFF00315E),
        waitingContainer = Color(0xFF133E6D),
        onWaitingContainer = Color(0xFFD6E9FF),
    )

/** WCAG 2.1 relative luminance computed in pure Kotlin so unit tests run identically on JVM. */
fun relativeLuminance(color: Color): Double {
    fun linearize(channel: Float): Double {
        val c = channel.toDouble().coerceIn(0.0, 1.0)
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * linearize(color.red) +
        0.7152 * linearize(color.green) +
        0.0722 * linearize(color.blue)
}

/** WCAG 2.1 contrast ratio in [1.0, 21.0]. */
fun contrastRatio(
    foreground: Color,
    background: Color,
): Double {
    val l1 = relativeLuminance(foreground)
    val l2 = relativeLuminance(background)
    val lighter = max(l1, l2)
    val darker = min(l1, l2)
    return (lighter + 0.05) / (darker + 0.05)
}

/**
 * Gently adjusts [foreground] toward pure white or deep ink until it reaches [minContrast]
 * against [background], preserving hue as much as possible.
 */
fun ensureMinimumContrast(
    foreground: Color,
    background: Color,
    minContrast: Double = 4.5,
    preferLight: Boolean = relativeLuminance(background) < 0.25,
): Color {
    if (contrastRatio(foreground, background) >= minContrast) return foreground
    val target = if (preferLight) Color.White else Color(0xFF0D0B0A)
    var low = 0f
    var high = 1f
    var best = target
    repeat(16) {
        val mid = (low + high) / 2f
        val candidate = lerp(foreground, target, mid)
        if (contrastRatio(candidate, background) >= minContrast) {
            best = candidate
            high = mid
        } else {
            low = mid
        }
    }
    return best
}

/**
 * Produces semantic status colors harmonized subtly with [colorScheme.primary] when Dynamic Color
 * is active, while clamping foreground/container pairs to WCAG AA (>= 4.5:1) contrast.
 */
fun harmonizeSemanticColors(
    colorScheme: ColorScheme,
    isDark: Boolean,
    harmonizeWithPrimary: Boolean,
): HermesSemanticColors {
    val base = if (isDark) WarmPaperDarkSemanticColors else WarmPaperLightSemanticColors
    val danger =
        ensureMinimumContrast(colorScheme.error, colorScheme.surface, minContrast = 4.5, preferLight = isDark)
    val onDangerContainer =
        ensureMinimumContrast(
            colorScheme.onErrorContainer,
            colorScheme.errorContainer,
            minContrast = 4.5,
            preferLight = isDark,
        )
    if (!harmonizeWithPrimary) {
        return base.copy(
            danger = colorScheme.error,
            onDanger = colorScheme.onError,
            dangerContainer = colorScheme.errorContainer,
            onDangerContainer = colorScheme.onErrorContainer,
        )
    }

    fun blendRole(
        accent: Color,
        onAccent: Color,
        container: Color,
        onContainer: Color,
    ): QuadrupleColors {
        val blendedAccent =
            ensureMinimumContrast(
                foreground = lerp(accent, colorScheme.primary, 0.12f),
                background = colorScheme.surface,
                minContrast = 4.5,
                preferLight = isDark,
            )
        val blendedOnAccent =
            ensureMinimumContrast(
                foreground = onAccent,
                background = blendedAccent,
                minContrast = 4.5,
                preferLight = relativeLuminance(blendedAccent) < 0.25,
            )
        val blendedContainer = lerp(container, colorScheme.primaryContainer, 0.12f)
        val blendedOnContainer =
            ensureMinimumContrast(
                foreground = lerp(onContainer, colorScheme.onPrimaryContainer, 0.10f),
                background = blendedContainer,
                minContrast = 4.5,
                preferLight = isDark,
            )
        return QuadrupleColors(blendedAccent, blendedOnAccent, blendedContainer, blendedOnContainer)
    }

    val success = blendRole(base.success, base.onSuccess, base.successContainer, base.onSuccessContainer)
    val warning = blendRole(base.warning, base.onWarning, base.warningContainer, base.onWarningContainer)
    val waiting = blendRole(base.waiting, base.onWaiting, base.waitingContainer, base.onWaitingContainer)

    return HermesSemanticColors(
        success = success.accent,
        onSuccess = success.onAccent,
        successContainer = success.container,
        onSuccessContainer = success.onContainer,
        warning = warning.accent,
        onWarning = warning.onAccent,
        warningContainer = warning.container,
        onWarningContainer = warning.onContainer,
        danger = danger,
        onDanger = colorScheme.onError,
        dangerContainer = colorScheme.errorContainer,
        onDangerContainer = onDangerContainer,
        waiting = waiting.accent,
        onWaiting = waiting.onAccent,
        waitingContainer = waiting.container,
        onWaitingContainer = waiting.onContainer,
    )
}

private data class QuadrupleColors(
    val accent: Color,
    val onAccent: Color,
    val container: Color,
    val onContainer: Color,
)

fun paletteFromScheme(
    colorScheme: ColorScheme,
    semantic: HermesSemanticColors,
    isDark: Boolean,
): Palette =
    Palette(
        bg = colorScheme.surface,
        ink = colorScheme.onSurface,
        ink2 = colorScheme.onSurfaceVariant,
        line = colorScheme.outlineVariant,
        field = colorScheme.surfaceContainerHigh,
        chip = colorScheme.surfaceContainerLowest,
        accent = colorScheme.primary,
        waitingInput = semantic.waiting,
        accentInk = colorScheme.onPrimary,
        bubble = colorScheme.primaryContainer,
        surface = colorScheme.surfaceContainerLow,
        raised = colorScheme.surfaceContainerHigh,
        accentSoft = colorScheme.secondaryContainer,
        accentDeep =
            lerp(
                colorScheme.primary,
                if (isDark) colorScheme.onPrimary else colorScheme.onSurface,
                0.22f,
            ),
        success = semantic.success,
        danger = semantic.danger,
        shadow = if (isDark) Color.Black else lerp(Color.Black, colorScheme.primary, 0.20f),
    )

val LightPalette: Palette =
    paletteFromScheme(
        colorScheme = WarmPaperLightColorScheme,
        semantic = WarmPaperLightSemanticColors,
        isDark = false,
    )

val DarkPalette: Palette =
    paletteFromScheme(
        colorScheme = WarmPaperDarkColorScheme,
        semantic = WarmPaperDarkSemanticColors,
        isDark = true,
    )

val LocalPalette = staticCompositionLocalOf { LightPalette }

val LocalHermesSemanticColors = staticCompositionLocalOf { WarmPaperLightSemanticColors }

internal val LocalActionAccent = staticCompositionLocalOf { Color.Unspecified }

@Immutable
internal data class ThemePackV2Style(
    val bubbleShape: BubbleShapePreset = BubbleShapePreset.ROUNDED,
    val density: DensityPreset = DensityPreset.COMFORTABLE,
    val layout: LayoutPreset = LayoutPreset.FOCUSED,
    val fontFamily: FontFamilyPreset = FontFamilyPreset.SYSTEM,
    val fontScale: FontScalePreset = FontScalePreset.DEFAULT,
) {
    val composeFontFamily: FontFamily
        get() =
            when (fontFamily) {
                FontFamilyPreset.SYSTEM -> FontFamily.SansSerif
                FontFamilyPreset.SERIF -> FontFamily.Serif
                FontFamilyPreset.MONO -> FontFamily.Monospace
            }
}

internal val LocalThemePackV2Style = staticCompositionLocalOf { ThemePackV2Style() }

internal fun resolveThemePackV2Style(pack: ThemePackV2?): ThemePackV2Style =
    if (pack == null) {
        ThemePackV2Style()
    } else {
        ThemePackV2Style(
            bubbleShape = pack.bubbleShape,
            density = pack.density,
            layout = pack.layout,
            fontFamily = pack.fontFamily,
            fontScale = pack.fontScale,
        )
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun resolveThemeShapes(
    base: Shapes,
    bubbleShape: BubbleShapePreset,
): Shapes {
    if (bubbleShape == BubbleShapePreset.ROUNDED) return base
    val mediumRadius = bubbleShape.cornerRadius
    val smallRadius = (mediumRadius * 0.72f).coerceAtLeast(4.dp)
    val largeRadius = (mediumRadius * 1.25f).coerceAtMost(28.dp)
    return base.copy(
        small = RoundedCornerShape(smallRadius),
        medium = RoundedCornerShape(mediumRadius),
        large = RoundedCornerShape(largeRadius),
    )
}

internal fun resolveThemeTypography(
    base: Typography,
    style: ThemePackV2Style,
): Typography {
    if (style.fontFamily == FontFamilyPreset.SYSTEM && style.fontScale == FontScalePreset.DEFAULT) {
        return base
    }
    val family = style.composeFontFamily
    val scale = style.fontScale.multiplier
    fun TextStyle.scaled(): TextStyle =
        copy(
            fontFamily = family,
            fontSize = fontSize * scale,
            lineHeight = lineHeight * scale,
        )
    return base.copy(
        displaySmall = base.displaySmall.scaled(),
        headlineLarge = base.headlineLarge.scaled(),
        headlineMedium = base.headlineMedium.scaled(),
        headlineSmall = base.headlineSmall.scaled(),
        titleLarge = base.titleLarge.scaled(),
        titleMedium = base.titleMedium.scaled(),
        titleSmall = base.titleSmall.scaled(),
        bodyLarge = base.bodyLarge.scaled(),
        bodyMedium = base.bodyMedium.scaled(),
        bodySmall = base.bodySmall.scaled(),
        labelLarge = base.labelLarge.scaled(),
        labelMedium = base.labelMedium.scaled(),
        labelSmall = base.labelSmall.scaled(),
    )
}

/** Adds OpenType tabular figures (`tnum`) so timers, token counts, and badges never jitter. */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

val HermesCodeTextStyle: TextStyle =
    TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 12.5.sp,
        lineHeight = 18.sp,
    )

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
val HermesShapes: Shapes =
    Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(24.dp),
        extraLarge = RoundedCornerShape(28.dp),
        largeIncreased = RoundedCornerShape(26.dp),
        extraLargeIncreased = RoundedCornerShape(32.dp),
        extraExtraLarge = RoundedCornerShape(40.dp),
    )

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
val HermesTypography: Typography =
    Typography(
        displaySmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 32.sp,
                lineHeight = 40.sp,
            ),
        headlineLarge =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 30.sp,
                lineHeight = 38.sp,
            ),
        headlineMedium =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 26.sp,
                lineHeight = 34.sp,
            ),
        headlineSmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 22.sp,
                lineHeight = 30.sp,
            ),
        titleLarge =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 20.sp,
                lineHeight = 28.sp,
            ),
        titleMedium =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 16.sp,
                lineHeight = 22.sp,
            ),
        titleSmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
        bodyLarge =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 15.5.sp,
                lineHeight = 24.sp,
            ),
        bodyMedium =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
        bodySmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            ),
        labelLarge =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
        labelMedium =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            ),
        labelSmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp,
                lineHeight = 14.sp,
            ),
        headlineMediumEmphasized =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 28.sp,
                lineHeight = 36.sp,
            ),
        headlineSmallEmphasized =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 22.sp,
                lineHeight = 30.sp,
            ),
        titleLargeEmphasized =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 20.sp,
                lineHeight = 28.sp,
            ),
        titleMediumEmphasized =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                lineHeight = 22.sp,
            ),
        titleSmallEmphasized =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
        labelLargeEmphasized =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
    )

internal fun ThemePackV2.overridesLegacyColorSource(): Boolean =
    customLight != null ||
        customDark != null ||
        presetId != ThemePresetCatalog.windowLight.id ||
        accent != AccentSelection.ThemeDefault ||
        source != "builtin"

fun resolveColorScheme(
    context: Context?,
    colorSource: HermesColorSource,
    isDark: Boolean,
): ColorScheme = resolveColorScheme(context, colorSource, isDark, activeThemePackV2 = null)

internal fun resolveColorScheme(
    context: Context?,
    colorSource: HermesColorSource,
    isDark: Boolean,
    activeThemePackV2: ThemePackV2?,
): ColorScheme {
    if (activeThemePackV2 != null && !activeThemePackV2.useDynamicColor && activeThemePackV2.overridesLegacyColorSource()) {
        return activeThemePackV2.resolveColorScheme(isDark)
    }
    val useDynamic = (colorSource == HermesColorSource.DYNAMIC || activeThemePackV2?.useDynamicColor == true) && context != null
    return when {
        useDynamic && isDark -> dynamicDarkColorScheme(context)
        useDynamic -> dynamicLightColorScheme(context)
        colorSource == HermesColorSource.WARM_PAPER && isDark -> WarmPaperDarkColorScheme
        colorSource == HermesColorSource.WARM_PAPER -> WarmPaperLightColorScheme
        isDark -> IndigoDarkColorScheme
        else -> IndigoLightColorScheme
    }
}

fun resolveWindowAppearance(
    colorScheme: ColorScheme,
    isDark: Boolean,
): HermesWindowAppearance =
    HermesWindowAppearance(
        isDark = isDark,
        backgroundColor = colorScheme.surface,
        statusBarColor = Color.Transparent,
        navigationBarColor = Color.Transparent,
        lightStatusBars = !isDark,
        lightNavigationBars = !isDark,
    )

fun resolveWindowAppearance(
    context: Context?,
    config: HermesAppearanceConfig,
    systemDark: Boolean,
): HermesWindowAppearance = resolveWindowAppearance(context, config, systemDark, activeThemePackV2 = null)

internal fun resolveWindowAppearance(
    context: Context?,
    config: HermesAppearanceConfig,
    systemDark: Boolean,
    activeThemePackV2: ThemePackV2?,
): HermesWindowAppearance {
    val effectiveDark =
        if (activeThemePackV2 != null && activeThemePackV2.overridesLegacyColorSource()) {
            activeThemePackV2.themeMode.resolveDark(systemDark)
        } else {
            config.resolveDarkTheme(systemDark)
        }
    val scheme = resolveColorScheme(context, config.colorSource, effectiveDark, activeThemePackV2)
    return resolveWindowAppearance(scheme, effectiveDark)
}

fun resolveWindowAppearance(
    context: Context?,
    preferences: HermesThemePreferences,
    systemDark: Boolean,
): HermesWindowAppearance = resolveWindowAppearance(context, preferences.config, systemDark)

/** Login, chat and settings use the same local appearance preferences. */
@Composable
fun HermesTheme(
    preferences: HermesThemePreferences,
    minimal: Boolean = false,
    content: @Composable () -> Unit,
) {
    HermesThemeWithV2(
        preferences = preferences,
        minimal = minimal,
        themeV2Store = null,
        content = content,
    )
}

@Composable
internal fun HermesThemeWithV2(
    preferences: HermesThemePreferences,
    minimal: Boolean = false,
    themeV2Store: ThemeV2Store? = null,
    content: @Composable () -> Unit,
) {
    val appearance = preferences.config.forMode(minimal)
    val activePack =
        if (themeV2Store != null && !minimal) {
            themeV2Store.active.collectAsState().value
        } else {
            null
        }
    val effectiveThemeMode =
        if (activePack != null && activePack.overridesLegacyColorSource()) {
            activePack.themeMode
        } else {
            appearance.themeMode
        }
    val effectiveReduceMotion = appearance.reduceMotion || (activePack?.reduceMotion == true)
    CompositionLocalProvider(
        LocalHermesThemePreferences provides preferences,
        LocalThemeV2Store provides themeV2Store,
        LocalActiveThemePackV2 provides activePack,
        LocalReduceMotion provides effectiveReduceMotion,
    ) {
        HermesThemeInternal(
            colorSource = appearance.colorSource,
            themeMode = effectiveThemeMode,
            darkTheme = effectiveThemeMode.resolveDark(isSystemInDarkTheme()),
            reading = appearance.reading,
            activeThemePackV2 = activePack,
            content = content,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HermesTheme(
    colorSource: HermesColorSource = HermesColorSource.INDIGO,
    themeMode: HermesThemeMode = HermesThemeMode.SYSTEM,
    darkTheme: Boolean = themeMode.resolveDark(isSystemInDarkTheme()),
    reading: ReadingStyle = ReadingStyle(),
    content: @Composable () -> Unit,
) {
    HermesThemeInternal(
        colorSource = colorSource,
        themeMode = themeMode,
        darkTheme = darkTheme,
        reading = reading,
        activeThemePackV2 = null,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HermesThemeInternal(
    colorSource: HermesColorSource,
    themeMode: HermesThemeMode,
    darkTheme: Boolean,
    reading: ReadingStyle,
    activeThemePackV2: ThemePackV2?,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scheme = resolveColorScheme(context, colorSource, darkTheme, activeThemePackV2)
    val usingV2Pack =
        activeThemePackV2 != null && !activeThemePackV2.useDynamicColor && activeThemePackV2.overridesLegacyColorSource()
    val semantic =
        harmonizeSemanticColors(
            colorScheme = scheme,
            isDark = darkTheme,
            harmonizeWithPrimary = colorSource == HermesColorSource.DYNAMIC || usingV2Pack,
        )
    val palette =
        if (!usingV2Pack && colorSource == HermesColorSource.WARM_PAPER) {
            if (darkTheme) DarkPalette else LightPalette
        } else {
            paletteFromScheme(scheme, semantic, darkTheme)
        }
    val appearance = HermesAppearanceConfig(colorSource, themeMode, LocalReduceMotion.current, reading)
    val v2Style = resolveThemePackV2Style(activeThemePackV2)
    val effectiveShapes = resolveThemeShapes(HermesShapes, v2Style.bubbleShape)
    val effectiveTypography = resolveThemeTypography(HermesTypography, v2Style)

    CompositionLocalProvider(
        LocalPalette provides palette,
        LocalHermesSemanticColors provides semantic,
        LocalHermesAppearance provides appearance,
        LocalActionAccent provides scheme.tertiary,
        LocalThemePackV2Style provides v2Style,
    ) {
        MaterialExpressiveTheme(
            colorScheme = scheme,
            motionScheme = MotionScheme.expressive(),
            shapes = effectiveShapes,
            typography = effectiveTypography,
        ) {
            Surface(color = scheme.surface, contentColor = scheme.onSurface, content = content)
        }
    }
}
