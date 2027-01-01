package app.hermes.android.designsystem

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import app.hermes.android.AccentSelection
import app.hermes.android.LocalActionAccent
import app.hermes.android.LocalHermesAppearance
import app.hermes.android.LocalHermesLocale
import app.hermes.android.LocalLocalizedContext
import app.hermes.android.LocalPalette
import app.hermes.android.ProvideHermesLocaleLayoutDirection
import app.hermes.android.ThemeColorTokens
import app.hermes.android.paletteFromScheme
import app.hermes.android.resolveColorScheme
import app.hermes.android.resolveTokens

/**
 * Hermes Android 四套官方主题包（对齐 `docs/design-system/hermes-tokens.json` 与外观系统规范）。
 */
enum class HermesThemePack(
    val tokenKey: String,
    val label: String,
    val description: String,
) {
    Window("window", "窗光", "钴蓝、暖白与一束金色（默认主色板）"),
    Paper("paper", "Hermes 暖纸", "柔和米白与陶土橙阅读配色"),
    Forest("forest", "森林随色", "清润青绿与柔和薄荷绿静态色板"),
    Dynamic("dynamic", "跟随壁纸", "Android 14+ 按系统壁纸自动生成配色"),
}

/** 明暗外观模式覆盖项。 */
enum class HermesThemeMode(
    val tokenKey: String,
    val label: String,
) {
    System("system", "跟随系统"),
    Light("light", "浅色"),
    Dark("dark", "深色"),
    ;

    fun resolveDark(systemDark: Boolean): Boolean =
        when (this) {
            System -> systemDark
            Light -> false
            Dark -> true
        }
}

/** 壁纸底纹形态（对齐原型 `.wp-mist` / `.wp-photo` 与全新单一主题包规范）。 */
enum class HermesWallpaperKind(
    val tokenKey: String,
    val label: String,
) {
    Plain("plain", "纯色"),
    Mist("mist", "晨雾"),
    Photo("photo", "本机图片"),
}

private val ThemePackSha256Regex = Regex("[0-9a-f]{64}")

/**
 * 全新单一主题包规范（已拍板 D-05）：
 * - 彻底替代旧版主题包格式，**不提供旧格式兼容垫片或双格式并存解码**；
 * - 导入旧版或未知格式主题包时直接通过 [validateFormat] 拒绝并展示中文提示 [UNSUPPORTED_FORMAT_MESSAGE]。
 */
@Immutable
data class HermesThemePackSpec(
    val format: String = FORMAT_ID,
    val specVersion: Int = SPEC_VERSION,
    val themePack: HermesThemePack = HermesThemePack.Window,
    val themeMode: HermesThemeMode = HermesThemeMode.System,
    val darkBase: HermesDarkBase = HermesDarkBase.Standard,
    val fontFamilyMode: HermesFontFamilyMode = HermesFontFamilyMode.SystemSans,
    val readingSize: HermesReadingSize = HermesReadingSize.Standard,
    val density: HermesDensity = HermesDensity.Standard,
    val bubbleShapeStyle: HermesBubbleShapeStyle = HermesBubbleShapeStyle.Rounded,
    val botBubbleEnabled: Boolean = false,
    val wallpaperKind: HermesWallpaperKind = HermesWallpaperKind.Plain,
    val wallpaperAreas: HermesWallpaperAreasState = HermesWallpaperAreasState(),
    val wallpaperDimPercent: Int = 40,
    val wallpaperBlur: Int = 0,
    val wallpaperOpacityPercent: Int = 12,
    val wallpaperZoomPercent: Int = 100,
    val wallpaperFocusLeftPercent: Int = 50,
    val wallpaperFocusTopPercent: Int = 50,
    val wallpaperSha256: String? = null,
    val reduceMotion: Boolean = false,
    val name: String? = null,
    val source: String = "builtin",
    val skinEtag: String? = null,
    val accent: AccentSelection = AccentSelection.ThemeDefault,
    val tintBackground: Boolean = true,
    val customLight: ThemeColorTokens? = null,
    val customDark: ThemeColorTokens? = null,
    /** Installation identity is local and must never be taken from a shared file. */
    val installedKey: String? = null,
) {
    init {
        require(validateFormat(format, specVersion)) { UNSUPPORTED_FORMAT_MESSAGE }
        require(installedKey == null || ThemePackSha256Regex.matches(installedKey))
        require(name == null || name.isNotBlank() && name.length <= 128)
        require(source.isNotBlank() && source.length <= 128)
        require(skinEtag == null || skinEtag.isNotBlank() && skinEtag.length <= 128)
        require(wallpaperAreas.activeCount >= 1) { "壁纸至少需启用 1 个显示区域" }
        require(wallpaperDimPercent in 0..100)
        require(wallpaperBlur in 0..4)
        require(wallpaperOpacityPercent in 3..20)
        require(wallpaperZoomPercent in 100..250)
        require(wallpaperFocusLeftPercent in 0..100)
        require(wallpaperFocusTopPercent in 0..100)
        require(
            if (wallpaperKind == HermesWallpaperKind.Photo) {
                wallpaperSha256 != null && ThemePackSha256Regex.matches(wallpaperSha256)
            } else {
                wallpaperSha256 == null
            },
        ) { "本机图片壁纸必须提供 64 位小写 SHA-256 摘要，其余模式不得携带图片摘要" }
    }

    companion object {
        const val FORMAT_ID: String = "hermes-compose-theme-pack"
        const val SPEC_VERSION: Int = 1
        const val UNSUPPORTED_FORMAT_MESSAGE: String = "不支持该旧版或未知主题包格式，请使用新版 Hermes 主题包。"

        /** 仅接受全新的单一主题包格式与版本号，严格拒绝旧格式。 */
        fun validateFormat(
            format: String?,
            specVersion: Int?,
        ): Boolean = format == FORMAT_ID && specVersion == SPEC_VERSION
    }
}

/** 系统状态栏与导航栏边缘到边缘（Edge-to-Edge）窗口着色快照。 */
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

/**
 * 解析目标主题包对应的 Material 3 [ColorScheme]。
 *
 * - Android 14+（`minSdk = 34`）在 [HermesThemePack.Dynamic] 且 [context] 可用时优先取系统壁纸动态色；
 * - 离线预览或 JVM 单元测试无 [context] 时自动回退至与原型 `.phone.pal-dynamic` 一致的森林随色静态色板；
 * - 深色模式下可进一步叠加 [HermesDarkBase.PureBlack] 或 [HermesDarkBase.WarmBlack] 基底。
 */
fun resolveHermesColorScheme(
    context: Context?,
    themePack: HermesThemePack,
    darkTheme: Boolean,
    darkBase: HermesDarkBase = HermesDarkBase.Standard,
): ColorScheme {
    val useRuntimeDynamic = themePack == HermesThemePack.Dynamic && context != null
    val baseScheme =
        when {
            useRuntimeDynamic && darkTheme -> dynamicDarkColorScheme(context)
            useRuntimeDynamic -> dynamicLightColorScheme(context)
            themePack == HermesThemePack.Paper && darkTheme -> PaperDarkColorScheme
            themePack == HermesThemePack.Paper -> PaperLightColorScheme
            themePack == HermesThemePack.Forest && darkTheme -> ForestDarkColorScheme
            themePack == HermesThemePack.Forest -> ForestLightColorScheme
            themePack == HermesThemePack.Dynamic && darkTheme -> DynamicDarkFallbackColorScheme
            themePack == HermesThemePack.Dynamic -> DynamicLightFallbackColorScheme
            darkTheme -> WindowDarkColorScheme
            else -> WindowLightColorScheme
        }

    return if (darkTheme) baseScheme.withDarkBase(darkBase) else baseScheme
}

/** 计算与当前主题一致的 Android 14 Edge-to-Edge 透明系统栏外观。 */
fun resolveHermesWindowAppearance(
    colorScheme: ColorScheme,
    isDark: Boolean,
): HermesWindowAppearance =
    HermesWindowAppearance(
        isDark = isDark,
        backgroundColor = colorScheme.surface,
        statusBarColor = Color.Transparent,
        navigationBarColor = Color.Transparent,
        lightStatusBars = prefersDarkInk(colorScheme.surface),
        lightNavigationBars = prefersDarkInk(colorScheme.surface),
    )

/** 单一主题色解析入口：统一产出补齐后的 Material 3 [ColorScheme] 与 [HermesSemanticColors]。 */
fun resolveHermesThemeColors(
    spec: HermesThemePackSpec,
    darkTheme: Boolean,
    context: Context? = null,
): Pair<ColorScheme, HermesSemanticColors> {
    val hasCustomForMode =
        (if (darkTheme) spec.customDark != null else spec.customLight != null) ||
            spec.accent != AccentSelection.ThemeDefault
    val customTokens = if (hasCustomForMode) spec.resolveTokens(darkTheme, context) else null
    val colorScheme =
        completeHermesColorScheme(
            baseScheme = spec.resolveColorScheme(darkTheme, context),
            customTokens = customTokens,
            darkTheme = darkTheme,
            darkBase = spec.darkBase,
        )
    val harmonizeWithPrimary = spec.themePack == HermesThemePack.Dynamic && customTokens == null
    val semanticColors =
        resolveHermesSemanticColors(
            colorScheme = colorScheme,
            isDark = darkTheme,
            harmonizeWithPrimary = harmonizeWithPrimary,
            customTokens = customTokens,
            darkBase = spec.darkBase,
        )
    return colorScheme to semanticColors
}

/**
 * The active spec drives live screens, overlays and previews, including imported color tokens.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HermesTheme(
    spec: HermesThemePackSpec = HermesThemePackSpec(),
    darkTheme: Boolean = spec.themeMode.resolveDark(isSystemInDarkTheme()),
    windowProfile: HermesWindowProfile = rememberHermesWindowProfile(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val (colorScheme, semanticColors) =
        remember(context, configuration, spec, darkTheme) {
            resolveHermesThemeColors(spec = spec, darkTheme = darkTheme, context = context)
        }
    val typography =
        remember(spec.fontFamilyMode) {
            hermesTypography(spec.fontFamilyMode)
        }
    val textStyles =
        remember(spec.readingSize, spec.fontFamilyMode) {
            hermesTextStyles(spec.readingSize, spec.fontFamilyMode)
        }
    val dimens =
        remember(spec.density, spec.bubbleShapeStyle, windowProfile.windowClass) {
            hermesDimens(spec.density, spec.bubbleShapeStyle, windowProfile.windowClass)
        }
    val effectiveReducedMotion = spec.reduceMotion || rememberSystemReducedMotion()

    val drawingColors =
        remember(colorScheme, semanticColors, darkTheme) {
            paletteFromScheme(colorScheme, semanticColors, darkTheme)
        }
    CompositionLocalProvider(
        LocalPalette provides drawingColors,
        LocalHermesAppearance provides spec,
        LocalActionAccent provides colorScheme.tertiary,
        LocalHermesSemanticColors provides semanticColors,
        LocalHermesTextStyles provides textStyles,
        LocalHermesDimens provides dimens,
        LocalHermesWindowProfile provides windowProfile,
        LocalHermesReducedMotion provides effectiveReducedMotion,
    ) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
            shapes = HermesShapes,
            typography = typography,
        ) {
            val surfaceContent: @Composable () -> Unit = {
                Surface(
                    color = colorScheme.surface,
                    contentColor = colorScheme.onSurface,
                    content = content,
                )
            }
            if (LocalLocalizedContext.current == null) {
                ProvideHermesLocaleLayoutDirection(
                    effectiveLocale = LocalHermesLocale.current,
                    layoutDirection = LocalLayoutDirection.current,
                    content = surfaceContent,
                )
            } else {
                surfaceContent()
            }
        }
    }
}

/**
 * Hermes 设计系统统一访问器。所有组件层与业务页面均应通过 `HermesDesign.*` 读取设计令牌，
 * 避免硬编码色值、字号、间距或动效时长。
 */
object HermesDesign {
    val colors: ColorScheme
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.colorScheme

    val semanticColors: HermesSemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalHermesSemanticColors.current

    val typography: Typography
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.typography

    val textStyles: HermesTextStyles
        @Composable
        @ReadOnlyComposable
        get() = LocalHermesTextStyles.current

    val dimens: HermesDimens
        @Composable
        @ReadOnlyComposable
        get() = LocalHermesDimens.current

    val windowProfile: HermesWindowProfile
        @Composable
        @ReadOnlyComposable
        get() = LocalHermesWindowProfile.current

    val shapes: Shapes
        @Composable
        @ReadOnlyComposable
        get() = MaterialTheme.shapes

    val motion: HermesMotionTokens
        get() = HermesMotionTokens

    val reducedMotion: Boolean
        @Composable
        @ReadOnlyComposable
        get() = LocalHermesReducedMotion.current
}
