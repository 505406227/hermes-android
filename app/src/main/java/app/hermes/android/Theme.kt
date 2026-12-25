package app.hermes.android

import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import app.hermes.android.designsystem.HermesSemanticColors
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWindowAppearance
import app.hermes.android.designsystem.WindowLightColorScheme
import app.hermes.android.designsystem.WindowLightSemanticColors
import app.hermes.android.designsystem.hermesTextStyles
import app.hermes.android.designsystem.resolveHermesThemeColors
import app.hermes.android.designsystem.resolveHermesWindowAppearance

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

/** Projection for existing Spannables, custom drawing and list rows. All colors come from the live theme. */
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
        chip = if (isDark) colorScheme.surfaceContainerHigh else colorScheme.surfaceContainerLowest,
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
        shadow =
            if (isDark) {
                semantic.scrim.copy(alpha = 1f)
            } else {
                lerp(semantic.scrim.copy(alpha = 1f), colorScheme.primary, 0.20f)
            },
    )

val LightPalette = paletteFromScheme(WindowLightColorScheme, WindowLightSemanticColors, isDark = false)
val LocalPalette = staticCompositionLocalOf { LightPalette }

internal val LocalActionAccent = staticCompositionLocalOf { Color.Unspecified }

val HermesCodeTextStyle: TextStyle = hermesTextStyles().codeBlock

fun resolveWindowAppearance(
    context: Context?,
    config: HermesThemePackSpec,
    systemDark: Boolean,
): HermesWindowAppearance {
    val dark = config.themeMode.resolveDark(systemDark)
    return resolveHermesWindowAppearance(resolveHermesThemeColors(config, dark, context).first, dark)
}

/** One preference snapshot drives the app, standalone activities and window system bars. */
@Composable
internal fun HermesAppTheme(
    preferences: HermesThemePreferences,
    minimal: Boolean = false,
    themeLibrary: ThemeLibrary? = null,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalHermesThemePreferences provides preferences,
        LocalThemeLibrary provides themeLibrary,
        LocalMinimalMode provides minimal,
    ) {
        HermesTheme(spec = preferences.config.forMode(minimal), content = content)
    }
}
