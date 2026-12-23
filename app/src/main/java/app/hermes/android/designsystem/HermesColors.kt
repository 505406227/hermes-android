package app.hermes.android.designsystem

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import app.hermes.android.ThemeColorTokens
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 深色模式底色基底（对应原型 `.phone.dark` / `.dark-pure-black` / `.dark-warm-black`）。
 */
enum class HermesDarkBase(
    val tokenKey: String,
    val label: String,
) {
    Standard("std", "标准"),
    PureBlack("pure-black", "纯黑"),
    WarmBlack("warm-black", "暖黑"),
}

// =============================================================================
// 1. Window（窗光 · 默认主色板，对齐 .phone / .phone.dark 与 IndigoColors.kt）
// =============================================================================

val WindowLightColorScheme: ColorScheme =
    lightColorScheme(
        primary = Color(0xFF2947B6),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFDFE7FF),
        onPrimaryContainer = Color(0xFF152C70),
        inversePrimary = Color(0xFFADBFFF),
        secondary = Color(0xFF4C5877),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFE4E9F7),
        onSecondaryContainer = Color(0xFF212D4A),
        tertiary = Color(0xFF974021),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFE2B1),
        onTertiaryContainer = Color(0xFF522309),
        background = Color(0xFFF9F9F6),
        onBackground = Color(0xFF171E35),
        surface = Color(0xFFF9F9F6),
        onSurface = Color(0xFF171E35),
        surfaceVariant = Color(0xFFE7EAF3),
        onSurfaceVariant = Color(0xFF485268),
        surfaceTint = Color(0xFF2947B6),
        inverseSurface = Color(0xFF25304C),
        inverseOnSurface = Color(0xFFF3F5FF),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
        outline = Color(0xFF737B92),
        outlineVariant = Color(0xFFCFD4DF),
        scrim = Color(0xFF10131C).copy(alpha = 0.34f),
        surfaceBright = Color(0xFFFFFFFD),
        surfaceDim = Color(0xFFD8DBE5),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF2F4F8),
        surfaceContainer = Color(0xFFEEF0F6),
        surfaceContainerHigh = Color(0xFFE7EAF3),
        surfaceContainerHighest = Color(0xFFE0E4EE),
    )

val WindowDarkColorScheme: ColorScheme =
    darkColorScheme(
        primary = Color(0xFFB1C4FF),
        onPrimary = Color(0xFF092873),
        primaryContainer = Color(0xFF283F90),
        onPrimaryContainer = Color(0xFFE2EAFF),
        inversePrimary = Color(0xFF2947B6),
        secondary = Color(0xFFC2CBE6),
        onSecondary = Color(0xFF192543),
        secondaryContainer = Color(0xFF34415F),
        onSecondaryContainer = Color(0xFFE2E9FC),
        tertiary = Color(0xFFFFB694),
        onTertiary = Color(0xFF512509),
        tertiaryContainer = Color(0xFF6C2D12),
        onTertiaryContainer = Color(0xFFFFDBCB),
        background = Color(0xFF101524),
        onBackground = Color(0xFFE5EAFA),
        surface = Color(0xFF101524),
        onSurface = Color(0xFFE5EAFA),
        surfaceVariant = Color(0xFF262E43),
        onSurfaceVariant = Color(0xFFB9C2D8),
        surfaceTint = Color(0xFFB1C4FF),
        inverseSurface = Color(0xFFE5EAFA),
        inverseOnSurface = Color(0xFF222D47),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
        outline = Color(0xFF8D96AD),
        outlineVariant = Color(0xFFE5EAFA).copy(alpha = 0.12f),
        scrim = Color(0xFF04060C).copy(alpha = 0.58f),
        surfaceBright = Color(0xFF38435B),
        surfaceDim = Color(0xFF101524),
        surfaceContainerLowest = Color(0xFF0B0F1B),
        surfaceContainerLow = Color(0xFF171E31),
        surfaceContainer = Color(0xFF1C2439),
        surfaceContainerHigh = Color(0xFF262E43),
        surfaceContainerHighest = Color(0xFF303952),
    )

// =============================================================================
// 2. Paper（Hermes 暖纸阅读色板，对齐 .phone.pal-paper / .phone.dark.pal-paper）
// =============================================================================

val PaperLightColorScheme: ColorScheme =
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
        tertiary = Color(0xFF974021),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFE2B1),
        onTertiaryContainer = Color(0xFF522309),
        background = Color(0xFFFBF8F3),
        onBackground = Color(0xFF1F1B16),
        surface = Color(0xFFFBF8F3),
        onSurface = Color(0xFF1F1B16),
        surfaceVariant = Color(0xFFEAE3D7),
        onSurfaceVariant = Color(0xFF645D54),
        surfaceTint = Color(0xFFC04D26),
        inverseSurface = Color(0xFF34302B),
        inverseOnSurface = Color(0xFFF7F1E9),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
        outline = Color(0xFF82796E),
        outlineVariant = Color(0xFFDDD5C9),
        scrim = Color(0xFF10131C).copy(alpha = 0.34f),
        surfaceBright = Color(0xFFFFFBF7),
        surfaceDim = Color(0xFFDFD7CB),
        surfaceContainerLowest = Color(0xFFFFFDF9),
        surfaceContainerLow = Color(0xFFF6F1E9),
        surfaceContainer = Color(0xFFF0EAE0),
        surfaceContainerHigh = Color(0xFFEAE3D7),
        surfaceContainerHighest = Color(0xFFE3DBCE),
    )

val PaperDarkColorScheme: ColorScheme =
    darkColorScheme(
        primary = Color(0xFFF59670),
        onPrimary = Color(0xFF4E1C07),
        primaryContainer = Color(0xFF5E2814),
        onPrimaryContainer = Color(0xFFFDE2D5),
        inversePrimary = Color(0xFFC04D26),
        secondary = Color(0xFFDEC2B1),
        onSecondary = Color(0xFF3E2D22),
        secondaryContainer = Color(0xFF3D3129),
        onSecondaryContainer = Color(0xFFF0DFD5),
        tertiary = Color(0xFFFFB694),
        onTertiary = Color(0xFF512509),
        tertiaryContainer = Color(0xFF6C2D12),
        onTertiaryContainer = Color(0xFFFFDBCB),
        background = Color(0xFF141210),
        onBackground = Color(0xFFEFEBE4),
        surface = Color(0xFF141210),
        onSurface = Color(0xFFEFEBE4),
        surfaceVariant = Color(0xFF2C2824),
        onSurfaceVariant = Color(0xFFBEB6AA),
        surfaceTint = Color(0xFFF59670),
        inverseSurface = Color(0xFFEFEBE4),
        inverseOnSurface = Color(0xFF322E29),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
        outline = Color(0xFF8D96AD),
        outlineVariant = Color(0xFFEFEBE4).copy(alpha = 0.12f),
        scrim = Color(0xFF04060C).copy(alpha = 0.58f),
        surfaceBright = Color(0xFF3B3630),
        surfaceDim = Color(0xFF141210),
        surfaceContainerLowest = Color(0xFF0E0C0A),
        surfaceContainerLow = Color(0xFF1C1916),
        surfaceContainer = Color(0xFF221F1B),
        surfaceContainerHigh = Color(0xFF2C2824),
        surfaceContainerHighest = Color(0xFF36312C),
    )

// =============================================================================
// 3. Forest（森林随色，对齐 .phone.pal-dynamic / .phone.dark.pal-dynamic）
// 4. Dynamic（Android 14+ 壁纸动态取色，离线预览与静态兜底复用 Forest 色阶）
// =============================================================================

val ForestLightColorScheme: ColorScheme =
    lightColorScheme(
        primary = Color(0xFF1F6A5C),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFC8EEE4),
        onPrimaryContainer = Color(0xFF032E26),
        inversePrimary = Color(0xFF85D6C3),
        secondary = Color(0xFF4A635C),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFDCEAE4),
        onSecondaryContainer = Color(0xFF142A24),
        tertiary = Color(0xFF974021),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFE2B1),
        onTertiaryContainer = Color(0xFF522309),
        background = Color(0xFFF7FBF9),
        onBackground = Color(0xFF14201D),
        surface = Color(0xFFF7FBF9),
        onSurface = Color(0xFF14201D),
        surfaceVariant = Color(0xFFE1E9E5),
        onSurfaceVariant = Color(0xFF485953),
        surfaceTint = Color(0xFF1F6A5C),
        inverseSurface = Color(0xFF24322E),
        inverseOnSurface = Color(0xFFEBF5F1),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
        outline = Color(0xFF6C7E77),
        outlineVariant = Color(0xFFC8D6D0),
        scrim = Color(0xFF10131C).copy(alpha = 0.34f),
        surfaceBright = Color(0xFFF7FBF9),
        surfaceDim = Color(0xFFD2DDD8),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFEFF5F2),
        surfaceContainer = Color(0xFFE9F0EC),
        surfaceContainerHigh = Color(0xFFE1E9E5),
        surfaceContainerHighest = Color(0xFFD7E2DD),
    )

val ForestDarkColorScheme: ColorScheme =
    darkColorScheme(
        primary = Color(0xFF85D6C3),
        onPrimary = Color(0xFF00382E),
        primaryContainer = Color(0xFF154C40),
        onPrimaryContainer = Color(0xFFC8EEE4),
        inversePrimary = Color(0xFF1F6A5C),
        secondary = Color(0xFFB2CCC3),
        onSecondary = Color(0xFF1B352E),
        secondaryContainer = Color(0xFF273C36),
        onSecondaryContainer = Color(0xFFD3E9E2),
        tertiary = Color(0xFFFFB694),
        onTertiary = Color(0xFF512509),
        tertiaryContainer = Color(0xFF6C2D12),
        onTertiaryContainer = Color(0xFFFFDBCB),
        background = Color(0xFF0F1513),
        onBackground = Color(0xFFE1ECE8),
        surface = Color(0xFF0F1513),
        onSurface = Color(0xFFE1ECE8),
        surfaceVariant = Color(0xFF24302B),
        onSurfaceVariant = Color(0xFFADC0B9),
        surfaceTint = Color(0xFF85D6C3),
        inverseSurface = Color(0xFFE1ECE8),
        inverseOnSurface = Color(0xFF24322E),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
        outline = Color(0xFF8D96AD),
        outlineVariant = Color(0xFFE1ECE8).copy(alpha = 0.12f),
        scrim = Color(0xFF04060C).copy(alpha = 0.58f),
        surfaceBright = Color(0xFF32413B),
        surfaceDim = Color(0xFF0F1513),
        surfaceContainerLowest = Color(0xFF0A0F0D),
        surfaceContainerLow = Color(0xFF161E1B),
        surfaceContainer = Color(0xFF1C2622),
        surfaceContainerHigh = Color(0xFF24302B),
        surfaceContainerHighest = Color(0xFF2E3C36),
    )

/** 静态预览与测试环境使用的动态取色兜底色板（对齐原型 `.phone.pal-dynamic` 森林随色）。 */
val DynamicLightFallbackColorScheme: ColorScheme = ForestLightColorScheme
val DynamicDarkFallbackColorScheme: ColorScheme = ForestDarkColorScheme

/** 将纯黑 AMOLED 或暖黑底色覆盖到任意深色 [ColorScheme] 的 6 级表面阶梯。 */
fun ColorScheme.withDarkBase(darkBase: HermesDarkBase): ColorScheme =
    when (darkBase) {
        HermesDarkBase.Standard -> this
        HermesDarkBase.PureBlack ->
            copy(
                background = Color(0xFF000000),
                surface = Color(0xFF000000),
                surfaceDim = Color(0xFF000000),
                surfaceContainerLowest = Color(0xFF000000),
                surfaceContainerLow = Color(0xFF0A0A0D),
                surfaceContainer = Color(0xFF121318),
                surfaceContainerHigh = Color(0xFF1C1D24),
                surfaceContainerHighest = Color(0xFF262730),
                surfaceVariant = Color(0xFF1C1D24),
            )
        HermesDarkBase.WarmBlack ->
            copy(
                background = Color(0xFF0D0B09),
                surface = Color(0xFF0D0B09),
                surfaceDim = Color(0xFF0D0B09),
                surfaceContainerLowest = Color(0xFF080605),
                surfaceContainerLow = Color(0xFF161310),
                surfaceContainer = Color(0xFF1E1A16),
                surfaceContainerHigh = Color(0xFF28231E),
                surfaceContainerHighest = Color(0xFF322C26),
                surfaceVariant = Color(0xFF28231E),
            )
    }

// =============================================================================
// 5. 扩展语义颜色模型（离线 / 弱网 / 权限 / 鉴权 / 部分成功 / 语法高亮 / 思考 / 引导 / 遮罩）
// =============================================================================

@Immutable
data class HermesStatusColors(
    val accent: Color,
    val onAccent: Color,
    val container: Color,
    val onContainer: Color,
)

@Immutable
data class HermesCodeSyntaxColors(
    val keyword: Color,
    val string: Color,
    val number: Color,
    val comment: Color,
    val annotation: Color,
    val type: Color,
    val lineNumber: Color,
    val container: Color,
    val headerContainer: Color,
    val plain: Color = Color.Unspecified,
    val function: Color = annotation,
    val punctuation: Color = comment,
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
    val info: Color,
    val onInfo: Color,
    val infoContainer: Color,
    val onInfoContainer: Color,
    val waiting: Color,
    val onWaiting: Color,
    val waitingContainer: Color,
    val onWaitingContainer: Color,
    val offline: HermesStatusColors,
    val weakNetwork: HermesStatusColors,
    val permissionRequired: HermesStatusColors,
    val authExpired: HermesStatusColors,
    val partialSuccess: HermesStatusColors,
    val userInterrupted: HermesStatusColors,
    val permissionRowSurface: Color,
    val thinkingContainer: Color,
    val thinkingPillContainer: Color,
    val onThinking: Color,
    val coachCardContainer: Color,
    val onCoachCard: Color,
    val onCoachCardSecondary: Color,
    val coachCardBorder: Color,
    val guidanceAccent: Color,
    val scrim: Color,
    val mediaOverlayScrim: Color,
    val mediaTagScrim: Color,
    val toastContainer: Color,
    val onToast: Color,
    val toastAction: Color,
    val dismissTargetIdle: Color,
    val dismissTargetHot: Color,
    val codeSyntax: HermesCodeSyntaxColors,
    val link: Color = info,
)

/** 纯 Kotlin 实现的 WCAG 2.1 相对亮度计算，确保 JVM 单测与真机一致。 */
fun relativeLuminance(color: Color): Double {
    fun linearize(channel: Float): Double {
        val c = channel.toDouble().coerceIn(0.0, 1.0)
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * linearize(color.red) +
        0.7152 * linearize(color.green) +
        0.0722 * linearize(color.blue)
}

/** WCAG 2.1 对比度比值，取值范围 [1.0, 21.0]。 */
fun contrastRatio(
    foreground: Color,
    background: Color,
): Double {
    val l1 = relativeLuminance(foreground)
    val l2 = relativeLuminance(background)
    return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
}

/** Status and navigation bars choose the higher-contrast icon ink for the actual surface. */
fun prefersDarkInk(background: Color): Boolean = contrastRatio(Color.Black, background) >= contrastRatio(Color.White, background)

/** 保持原色相，向高对比度收敛直到达到 [minContrast]（默认 WCAG AA 4.5:1）。 */
fun ensureMinimumContrast(
    foreground: Color,
    background: Color,
    minContrast: Double = 4.5,
    preferLight: Boolean = relativeLuminance(background) < 0.25,
): Color {
    if (contrastRatio(foreground, background) >= minContrast) return foreground
    val preferred = if (preferLight) Color.White else Color(0xFF0D0B0A)
    val target =
        when {
            contrastRatio(preferred, background) >= minContrast -> preferred
            prefersDarkInk(background) -> Color.Black
            else -> Color.White
        }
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

private fun ensureReadableOnSurfaces(
    foreground: Color,
    primaryBackground: Color,
    elevatedBackground: Color,
    minContrast: Double = 4.5,
): Color {
    val first =
        ensureMinimumContrast(
            foreground = foreground,
            background = primaryBackground,
            minContrast = minContrast,
            preferLight = !prefersDarkInk(primaryBackground),
        )
    if (contrastRatio(first, elevatedBackground) >= minContrast) return first
    val second =
        ensureMinimumContrast(
            foreground = first,
            background = elevatedBackground,
            minContrast = minContrast,
            preferLight = !prefersDarkInk(elevatedBackground),
        )
    return if (contrastRatio(second, primaryBackground) >= minContrast) second else first
}

/**
 * 补齐自定义或导入主题在 Material 3 [ColorScheme] 中缺失的容器与反色槽位，
 * 并确保深浅纯黑基底、柔色容器、选中态与前景文字均满足 WCAG AA（>= 4.5:1）。
 */
fun completeHermesColorScheme(
    baseScheme: ColorScheme,
    customTokens: ThemeColorTokens?,
    darkTheme: Boolean,
    darkBase: HermesDarkBase = HermesDarkBase.Standard,
): ColorScheme {
    if (customTokens == null) return baseScheme

    val surface = baseScheme.surface
    val surfaceIsDark = !prefersDarkInk(surface)
    val preserveDarkBaseSurfaces = darkTheme && darkBase != HermesDarkBase.Standard

    val surfaceContainerLow =
        if (preserveDarkBaseSurfaces) {
            baseScheme.surfaceContainerLow
        } else {
            val assistantSurface = Color(customTokens.bgAssistantBubble)
            when {
                assistantSurface != surface -> assistantSurface
                !darkTheme && baseScheme.surfaceContainerLow == surface -> baseScheme.surfaceContainer
                else -> baseScheme.surfaceContainerLow
            }
        }

    val onSurfaceBase = ensureReadableOnSurfaces(baseScheme.onSurface, surface, surfaceContainerLow, 4.5)
    val onSurface = ensureReadableOnSurfaces(onSurfaceBase, surface, baseScheme.surfaceContainerHigh, 4.5)
    val onSurfaceVariantBase = ensureReadableOnSurfaces(baseScheme.onSurfaceVariant, surface, surfaceContainerLow, 4.5)
    val onSurfaceVariant = ensureReadableOnSurfaces(onSurfaceVariantBase, surface, baseScheme.surfaceContainerHigh, 4.5)

    val primary = ensureMinimumContrast(baseScheme.primary, surface, 4.5, preferLight = surfaceIsDark)
    val onPrimary = ensureMinimumContrast(baseScheme.onPrimary, primary, 4.5, preferLight = !prefersDarkInk(primary))
    val primaryContainer = baseScheme.primaryContainer
    val onPrimaryContainer =
        ensureMinimumContrast(
            foreground = baseScheme.onPrimaryContainer,
            background = primaryContainer,
            minContrast = 4.5,
            preferLight = !prefersDarkInk(primaryContainer),
        )

    val secondary = ensureMinimumContrast(baseScheme.secondary, surface, 4.5, preferLight = surfaceIsDark)
    val onSecondary = ensureMinimumContrast(baseScheme.onSecondary, secondary, 4.5, preferLight = !prefersDarkInk(secondary))
    val secondaryContainer = Color(customTokens.bgSelected)
    val onSecondaryContainer =
        ensureMinimumContrast(
            foreground = onSurface,
            background = secondaryContainer,
            minContrast = 4.5,
            preferLight = !prefersDarkInk(secondaryContainer),
        )

    val tertiary = ensureMinimumContrast(Color(customTokens.statusInfo), surface, 4.5, preferLight = surfaceIsDark)
    val onTertiary = ensureMinimumContrast(baseScheme.onTertiary, tertiary, 4.5, preferLight = !prefersDarkInk(tertiary))
    val tertiaryContainer = Color(customTokens.statusInfoBg)
    val onTertiaryContainer =
        ensureMinimumContrast(
            foreground = tertiary,
            background = tertiaryContainer,
            minContrast = 4.5,
            preferLight = !prefersDarkInk(tertiaryContainer),
        )

    val error = ensureMinimumContrast(baseScheme.error, surface, 4.5, preferLight = surfaceIsDark)
    val onError = ensureMinimumContrast(baseScheme.onError, error, 4.5, preferLight = !prefersDarkInk(error))
    val errorContainer = baseScheme.errorContainer
    val onErrorContainer =
        ensureMinimumContrast(
            foreground = baseScheme.onErrorContainer,
            background = errorContainer,
            minContrast = 4.5,
            preferLight = !prefersDarkInk(errorContainer),
        )

    val inverseSurface = onSurface
    val inverseOnSurface =
        ensureMinimumContrast(
            foreground = Color(customTokens.textInverse),
            background = inverseSurface,
            minContrast = 4.5,
            preferLight = !prefersDarkInk(inverseSurface),
        )
    val inversePrimary =
        ensureMinimumContrast(
            foreground = primary,
            background = inverseSurface,
            minContrast = 4.5,
            preferLight = !prefersDarkInk(inverseSurface),
        )

    val surfaceBright =
        if (darkTheme) {
            baseScheme.surfaceContainerHighest
        } else {
            lerp(surface, Color.White, 0.35f)
        }
    val surfaceDim =
        if (darkTheme) {
            baseScheme.surfaceContainerLowest
        } else {
            lerp(surface, baseScheme.outlineVariant, 0.25f)
        }
    val scrim = Color(customTokens.shadowColor).copy(alpha = if (darkTheme) 0.58f else 0.34f)

    return baseScheme.copy(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = inversePrimary,
        secondary = secondary,
        onSecondary = onSecondary,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = onSecondaryContainer,
        tertiary = tertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        onBackground = onSurface,
        onSurface = onSurface,
        onSurfaceVariant = onSurfaceVariant,
        surfaceTint = primary,
        inverseSurface = inverseSurface,
        inverseOnSurface = inverseOnSurface,
        error = error,
        onError = onError,
        errorContainer = errorContainer,
        onErrorContainer = onErrorContainer,
        scrim = scrim,
        surfaceBright = surfaceBright,
        surfaceDim = surfaceDim,
        surfaceContainerLow = surfaceContainerLow,
    )
}

/**
 * 基于当前 [colorScheme] 与深浅模式生成完整的 [HermesSemanticColors]。
 * - 当提供 [customTokens] 时直接落地导入/定制的状态色、代码语义色、链接色与阴影色，并钳制 WCAG AA (>= 4.5:1)；
 * - 当开启 Android 14+ 动态取色时，对成功/告警色做 12% 主色调和并强制钳制 WCAG AA (>= 4.5:1)。
 */
fun resolveHermesSemanticColors(
    colorScheme: ColorScheme,
    isDark: Boolean,
    harmonizeWithPrimary: Boolean = false,
    customTokens: ThemeColorTokens? = null,
    darkBase: HermesDarkBase = HermesDarkBase.Standard,
): HermesSemanticColors {
    val surfaceIsDark = !prefersDarkInk(colorScheme.surface)
    val baseSuccess = if (isDark) Color(0xFF78DFA9) else Color(0xFF1F7A54)
    val baseOnSuccess = if (isDark) Color(0xFF003824) else Color(0xFFFFFFFF)
    val baseSuccessContainer = if (isDark) Color(0xFF114C33) else Color(0xFFD4F1E3)
    val baseOnSuccessContainer = if (isDark) Color(0xFFC6F7DD) else Color(0xFF063824)

    val baseWarning = if (isDark) Color(0xFFFFD58C) else Color(0xFF8C5800)
    val baseOnWarning = if (isDark) Color(0xFF422A00) else Color(0xFFFFFFFF)
    val baseWarningContainer = if (isDark) Color(0xFF4F3500) else Color(0xFFFFE9C2)
    val baseOnWarningContainer = if (isDark) Color(0xFFFFE6BA) else Color(0xFF362100)

    val success: Color
    val onSuccess: Color
    val successContainer: Color
    val onSuccessContainer: Color
    val warning: Color
    val onWarning: Color
    val warningContainer: Color
    val onWarningContainer: Color

    if (customTokens != null) {
        val rawSuccess = Color(customTokens.statusSuccess)
        success = ensureMinimumContrast(rawSuccess, colorScheme.surface, 4.5, preferLight = surfaceIsDark)
        onSuccess =
            ensureMinimumContrast(
                foreground = if (prefersDarkInk(success)) Color(0xFF0D0B0A) else Color.White,
                background = success,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(success),
            )
        successContainer = Color(customTokens.statusSuccessBg)
        onSuccessContainer =
            ensureMinimumContrast(
                foreground = rawSuccess,
                background = successContainer,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(successContainer),
            )

        val rawWarning = Color(customTokens.statusWarning)
        warning = ensureMinimumContrast(rawWarning, colorScheme.surface, 4.5, preferLight = surfaceIsDark)
        onWarning =
            ensureMinimumContrast(
                foreground = if (prefersDarkInk(warning)) Color(0xFF0D0B0A) else Color.White,
                background = warning,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(warning),
            )
        warningContainer = Color(customTokens.statusWarningBg)
        onWarningContainer =
            ensureMinimumContrast(
                foreground = rawWarning,
                background = warningContainer,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(warningContainer),
            )
    } else if (harmonizeWithPrimary) {
        success =
            ensureMinimumContrast(
                foreground = lerp(baseSuccess, colorScheme.primary, 0.12f),
                background = colorScheme.surface,
                minContrast = 4.5,
                preferLight = surfaceIsDark,
            )
        onSuccess =
            ensureMinimumContrast(
                foreground = baseOnSuccess,
                background = success,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(success),
            )
        successContainer = lerp(baseSuccessContainer, colorScheme.primaryContainer, 0.12f)
        onSuccessContainer =
            ensureMinimumContrast(
                foreground = lerp(baseOnSuccessContainer, colorScheme.onPrimaryContainer, 0.10f),
                background = successContainer,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(successContainer),
            )

        warning =
            ensureMinimumContrast(
                foreground = lerp(baseWarning, colorScheme.primary, 0.12f),
                background = colorScheme.surface,
                minContrast = 4.5,
                preferLight = surfaceIsDark,
            )
        onWarning =
            ensureMinimumContrast(
                foreground = baseOnWarning,
                background = warning,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(warning),
            )
        warningContainer = lerp(baseWarningContainer, colorScheme.primaryContainer, 0.12f)
        onWarningContainer =
            ensureMinimumContrast(
                foreground = lerp(baseOnWarningContainer, colorScheme.onPrimaryContainer, 0.10f),
                background = warningContainer,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(warningContainer),
            )
    } else {
        success = baseSuccess
        onSuccess = baseOnSuccess
        successContainer = baseSuccessContainer
        onSuccessContainer = baseOnSuccessContainer
        warning = baseWarning
        onWarning = baseOnWarning
        warningContainer = baseWarningContainer
        onWarningContainer = baseOnWarningContainer
    }

    val danger =
        if (customTokens != null || harmonizeWithPrimary) {
            ensureMinimumContrast(colorScheme.error, colorScheme.surface, 4.5, preferLight = surfaceIsDark)
        } else {
            colorScheme.error
        }
    val onDanger =
        if (customTokens != null || harmonizeWithPrimary) {
            ensureMinimumContrast(colorScheme.onError, danger, 4.5, preferLight = !prefersDarkInk(danger))
        } else {
            colorScheme.onError
        }
    val dangerContainer = colorScheme.errorContainer
    val onDangerContainer =
        if (customTokens != null || harmonizeWithPrimary) {
            ensureMinimumContrast(
                colorScheme.onErrorContainer,
                dangerContainer,
                4.5,
                preferLight = !prefersDarkInk(dangerContainer),
            )
        } else {
            colorScheme.onErrorContainer
        }

    val info: Color
    val onInfo: Color
    val infoContainer: Color
    val onInfoContainer: Color
    if (customTokens != null) {
        val rawInfo = Color(customTokens.statusInfo)
        info = ensureMinimumContrast(rawInfo, colorScheme.surface, 4.5, preferLight = surfaceIsDark)
        onInfo =
            ensureMinimumContrast(
                foreground = if (prefersDarkInk(info)) Color(0xFF0D0B0A) else Color.White,
                background = info,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(info),
            )
        infoContainer = Color(customTokens.statusInfoBg)
        onInfoContainer =
            ensureMinimumContrast(
                foreground = rawInfo,
                background = infoContainer,
                minContrast = 4.5,
                preferLight = !prefersDarkInk(infoContainer),
            )
    } else {
        info = colorScheme.primary
        onInfo = colorScheme.onPrimary
        infoContainer = colorScheme.primaryContainer
        onInfoContainer = colorScheme.onPrimaryContainer
    }

    val warningRole =
        HermesStatusColors(
            accent = warning,
            onAccent = onWarning,
            container = warningContainer,
            onContainer = onWarningContainer,
        )
    val dangerRole =
        HermesStatusColors(
            accent = danger,
            onAccent = onDanger,
            container = dangerContainer,
            onContainer = onDangerContainer,
        )
    val offlineContainer = colorScheme.surfaceContainerHigh
    val offlineRole =
        HermesStatusColors(
            accent = colorScheme.outline,
            onAccent = if (isDark) Color(0xFF0B0F1B) else Color(0xFFFFFFFF),
            container = offlineContainer,
            onContainer =
                ensureMinimumContrast(
                    colorScheme.onSurface,
                    offlineContainer,
                    4.5,
                    preferLight = !prefersDarkInk(offlineContainer),
                ),
        )
    val interruptedContainer = colorScheme.surfaceContainer
    val interruptedRole =
        HermesStatusColors(
            accent = colorScheme.onSurfaceVariant,
            onAccent = colorScheme.surface,
            container = interruptedContainer,
            onContainer =
                ensureMinimumContrast(
                    colorScheme.onSurfaceVariant,
                    interruptedContainer,
                    4.5,
                    preferLight = !prefersDarkInk(interruptedContainer),
                ),
        )

    val coachContainer = if (isDark) colorScheme.surfaceContainerHigh else colorScheme.surfaceContainerLowest
    val coachBorder =
        if (customTokens != null) {
            lerp(Color(customTokens.borderStrong), Color(customTokens.accentRing), if (isDark) 0.42f else 0.34f)
        } else if (isDark) {
            lerp(colorScheme.outline, colorScheme.primary, 0.42f)
        } else {
            lerp(colorScheme.outlineVariant, colorScheme.primary, 0.34f)
        }
    val guidanceAccent =
        if (customTokens != null) {
            ensureMinimumContrast(Color(customTokens.borderFocus), colorScheme.surface, 4.5, preferLight = surfaceIsDark)
        } else {
            colorScheme.primary
        }
    val scrimColor =
        if (customTokens != null) {
            Color(customTokens.shadowColor).copy(alpha = if (isDark) 0.58f else 0.34f)
        } else if (isDark) {
            Color(0xFF04060C).copy(alpha = 0.58f)
        } else {
            Color(0xFF10131C).copy(alpha = 0.34f)
        }
    val toastContainer =
        if (customTokens != null) {
            colorScheme.inverseSurface.copy(alpha = 0.95f)
        } else if (isDark) {
            Color(0xFF242B3E).copy(alpha = 0.96f)
        } else {
            Color(0xFF181B24).copy(alpha = 0.94f)
        }
    val onToast =
        if (customTokens != null) {
            colorScheme.inverseOnSurface
        } else if (isDark) {
            Color(0xFFF3F6FF)
        } else {
            Color(0xFFFFFFFF)
        }
    val toastAction =
        if (customTokens != null) {
            colorScheme.inversePrimary
        } else {
            Color(0xFF9EC0FF)
        }
    val linkColor =
        if (customTokens != null) {
            ensureMinimumContrast(Color(customTokens.textLink), colorScheme.surface, 4.5, preferLight = surfaceIsDark)
        } else {
            ensureMinimumContrast(colorScheme.primary, colorScheme.surface, 4.5, preferLight = surfaceIsDark)
        }

    val preserveDarkBaseSurfaces = isDark && darkBase != HermesDarkBase.Standard
    val codeContainer =
        if (customTokens != null && !preserveDarkBaseSurfaces) {
            Color(customTokens.bgCode)
        } else {
            colorScheme.surfaceContainer
        }
    val codeHeaderContainer =
        if (customTokens != null && !preserveDarkBaseSurfaces) {
            lerp(codeContainer, colorScheme.surfaceContainerHigh, 0.45f)
        } else {
            colorScheme.surfaceContainerHigh
        }
    val codeIsDark = !prefersDarkInk(codeContainer)

    fun codeInk(
        color: Color,
        minContrast: Double = 4.5,
    ): Color =
        ensureMinimumContrast(
            foreground = color,
            background = codeContainer,
            minContrast = minContrast,
            preferLight = codeIsDark,
        )

    val codeSyntax =
        if (customTokens != null) {
            val rawMuted = Color(customTokens.textMuted)
            HermesCodeSyntaxColors(
                keyword = codeInk(Color(customTokens.syntaxKeyword)),
                string = codeInk(Color(customTokens.syntaxString)),
                number = codeInk(Color(customTokens.syntaxNumber)),
                comment = codeInk(Color(customTokens.syntaxComment)),
                annotation = codeInk(Color(customTokens.statusWarning)),
                type = codeInk(Color(customTokens.syntaxType)),
                lineNumber = codeInk(lerp(codeContainer, rawMuted, 0.78f), minContrast = 3.0),
                container = codeContainer,
                headerContainer = codeHeaderContainer,
                plain = codeInk(Color(customTokens.textCode)),
                function = codeInk(Color(customTokens.syntaxFunction)),
                punctuation = codeInk(rawMuted),
            )
        } else {
            HermesCodeSyntaxColors(
                keyword = codeInk(colorScheme.primary),
                string = codeInk(success),
                number = codeInk(warning),
                comment = codeInk(colorScheme.outline),
                annotation = codeInk(warning),
                type = codeInk(colorScheme.tertiary),
                lineNumber = codeInk(lerp(codeContainer, colorScheme.outline, 0.72f), minContrast = 3.0),
                container = codeContainer,
                headerContainer = codeHeaderContainer,
                plain = codeInk(colorScheme.onSurface),
                function = codeInk(lerp(colorScheme.secondary, colorScheme.primary, 0.35f)),
                punctuation = codeInk(colorScheme.onSurfaceVariant),
            )
        }

    return HermesSemanticColors(
        success = success,
        onSuccess = onSuccess,
        successContainer = successContainer,
        onSuccessContainer = onSuccessContainer,
        warning = warning,
        onWarning = onWarning,
        warningContainer = warningContainer,
        onWarningContainer = onWarningContainer,
        danger = danger,
        onDanger = onDanger,
        dangerContainer = dangerContainer,
        onDangerContainer = onDangerContainer,
        info = info,
        onInfo = onInfo,
        infoContainer = infoContainer,
        onInfoContainer = onInfoContainer,
        waiting = colorScheme.primary,
        onWaiting = colorScheme.onPrimary,
        waitingContainer = colorScheme.primaryContainer,
        onWaitingContainer = colorScheme.onPrimaryContainer,
        offline = offlineRole,
        weakNetwork = warningRole,
        permissionRequired = warningRole,
        authExpired = dangerRole,
        partialSuccess = warningRole,
        userInterrupted = interruptedRole,
        permissionRowSurface = if (isDark) Color.Black.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.56f),
        thinkingContainer = colorScheme.surfaceContainerLow,
        thinkingPillContainer = colorScheme.surfaceContainer,
        onThinking = colorScheme.onSurfaceVariant,
        coachCardContainer = coachContainer,
        onCoachCard = colorScheme.onSurface,
        onCoachCardSecondary = colorScheme.onSurfaceVariant,
        coachCardBorder = coachBorder,
        guidanceAccent = guidanceAccent,
        scrim = scrimColor,
        mediaOverlayScrim = Color(0xFF0C101C).copy(alpha = 0.62f),
        mediaTagScrim = Color(0xFF0F1420).copy(alpha = 0.68f),
        toastContainer = toastContainer,
        onToast = onToast,
        toastAction = toastAction,
        dismissTargetIdle = Color(0xFF18181E).copy(alpha = 0.80f),
        dismissTargetHot = Color(0xFFDC2626),
        codeSyntax = codeSyntax,
        link = linkColor,
    )
}

val WindowLightSemanticColors: HermesSemanticColors =
    resolveHermesSemanticColors(WindowLightColorScheme, isDark = false)

val WindowDarkSemanticColors: HermesSemanticColors =
    resolveHermesSemanticColors(WindowDarkColorScheme, isDark = true)

val PaperLightSemanticColors: HermesSemanticColors =
    resolveHermesSemanticColors(PaperLightColorScheme, isDark = false)

val PaperDarkSemanticColors: HermesSemanticColors =
    resolveHermesSemanticColors(PaperDarkColorScheme, isDark = true)

val ForestLightSemanticColors: HermesSemanticColors =
    resolveHermesSemanticColors(ForestLightColorScheme, isDark = false)

val ForestDarkSemanticColors: HermesSemanticColors =
    resolveHermesSemanticColors(ForestDarkColorScheme, isDark = true)

val LocalHermesSemanticColors = staticCompositionLocalOf { WindowLightSemanticColors }
