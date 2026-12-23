package app.hermes.android.designsystem

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min

/**
 * 应用内消息字号 5 档（对齐原型 `.fs-0..fs-4` 和主题规格的 readingSize）。
 */
enum class HermesReadingSize(
    val label: String,
    val factor: Float,
    val baseMessageSp: Float,
) {
    Small("小", 0.86f, 12.9f),
    Compact("稍小", 0.93f, 14.0f),
    Standard("标准", 1.00f, 15.0f),
    Roomy("稍大", 1.12f, 16.8f),
    Large("大", 1.26f, 18.9f),
}

/**
 * 字体族切换（对齐原型 `.phone.font-serif` 与系统默认无衬线）。
 */
enum class HermesFontFamilyMode(
    val label: String,
) {
    SystemSans("系统默认"),
    NotoSerif("阅读衬线"),
    Monospace("等宽字体"),
    ;

    fun toFontFamily(): FontFamily =
        when (this) {
            SystemSans -> FontFamily.SansSerif
            NotoSerif -> FontFamily.Serif
            Monospace -> FontFamily.Monospace
        }
}

/**
 * Android 14 系统字体缩放阻尼曲线（对齐 `docs/design-system/01-foundations.md`）：
 * 正文遵循系统 `fontScale` (1.0x / 1.15x / 1.30x / 1.45x)，
 * 大标题与紧凑控件按阻尼比例缩放，防止 360dp 窄屏与短高横屏发生截断。
 */
@Immutable
data class HermesFontScaleCurve(
    val fontScale: Float,
    val headScale: Float,
    val ctrlScale: Float,
) {
    companion object {
        fun resolve(fontScale: Float): HermesFontScaleCurve {
            val clamped = fontScale.coerceIn(0.85f, 1.60f)
            return when {
                abs(clamped - 1.00f) < 0.03f -> HermesFontScaleCurve(1.00f, 1.00f, 1.00f)
                abs(clamped - 1.15f) < 0.03f -> HermesFontScaleCurve(1.15f, 1.12f, 1.10f)
                abs(clamped - 1.30f) < 0.03f -> HermesFontScaleCurve(1.30f, 1.22f, 1.20f)
                abs(clamped - 1.45f) < 0.03f -> HermesFontScaleCurve(1.45f, 1.30f, 1.28f)
                else ->
                    HermesFontScaleCurve(
                        fontScale = clamped,
                        headScale = min(1.34f, 1f + (clamped - 1f) * 0.68f).coerceAtLeast(0.85f),
                        ctrlScale = min(1.32f, 1f + (clamped - 1f) * 0.62f).coerceAtLeast(0.85f),
                    )
            }
        }
    }
}

/** CJK 与拉丁混排通用行高居中策略，避免中文上下偏心或拉丁音标被裁切。 */
val HermesLineHeightStyle: LineHeightStyle =
    LineHeightStyle(
        alignment = LineHeightStyle.Alignment.Center,
        trim = LineHeightStyle.Trim.None,
    )

/** 禁用多余平台字体留白，确保 Compose 布局高度与 4dp 网格精确对齐。 */
val HermesPlatformTextStyle: PlatformTextStyle =
    PlatformTextStyle(
        includeFontPadding = false,
    )

/** 启用 OpenType 等宽数字特性（`tnum`），使计时器、Token 计数、角标与表格数值列稳定不抖动。 */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

private fun cjkStyle(
    fontFamily: FontFamily,
    fontWeight: FontWeight,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    letterSpacing: TextUnit = 0.sp,
    tabular: Boolean = false,
    fontStyle: FontStyle = FontStyle.Normal,
): TextStyle =
    TextStyle(
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        fontStyle = fontStyle,
        fontSize = fontSize,
        lineHeight = lineHeight,
        letterSpacing = letterSpacing,
        fontFeatureSettings = if (tabular) "tnum" else null,
        lineHeightStyle = HermesLineHeightStyle,
        platformStyle = HermesPlatformTextStyle,
    )

/**
 * 构建 Material 3 Expressive [Typography]，同时兼容 `Theme.kt` 既有强调字阶与原型中英混排行高。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
fun hermesTypography(fontFamilyMode: HermesFontFamilyMode = HermesFontFamilyMode.SystemSans): Typography {
    val family = fontFamilyMode.toFontFamily()
    return Typography(
        displaySmall = cjkStyle(family, FontWeight.Normal, 32.sp, 40.sp),
        headlineLarge = cjkStyle(family, FontWeight.Normal, 30.sp, 38.sp),
        headlineMedium = cjkStyle(family, FontWeight.Normal, 26.sp, 34.sp),
        headlineSmall = cjkStyle(family, FontWeight.SemiBold, 22.sp, 28.6.sp),
        titleLarge = cjkStyle(family, FontWeight.SemiBold, 20.sp, 25.sp),
        titleMedium = cjkStyle(family, FontWeight.SemiBold, 16.sp, 20.sp, letterSpacing = 0.1.sp),
        titleSmall = cjkStyle(family, FontWeight.SemiBold, 14.5.sp, 19.6.sp),
        bodyLarge = cjkStyle(family, FontWeight.Normal, 15.sp, 24.9.sp),
        bodyMedium = cjkStyle(family, FontWeight.Normal, 13.5.sp, 20.3.sp),
        bodySmall = cjkStyle(family, FontWeight.Normal, 12.5.sp, 18.8.sp),
        labelLarge = cjkStyle(family, FontWeight.SemiBold, 13.5.sp, 18.sp),
        labelMedium = cjkStyle(family, FontWeight.SemiBold, 12.sp, 16.sp),
        labelSmall = cjkStyle(family, FontWeight.SemiBold, 11.sp, 14.3.sp, letterSpacing = 0.1.sp, tabular = true),
        headlineMediumEmphasized = cjkStyle(family, FontWeight.SemiBold, 28.sp, 36.sp),
        headlineSmallEmphasized = cjkStyle(family, FontWeight.Bold, 22.sp, 28.6.sp),
        titleLargeEmphasized = cjkStyle(family, FontWeight.Bold, 20.sp, 25.sp),
        titleMediumEmphasized = cjkStyle(family, FontWeight.Bold, 16.sp, 20.sp),
        titleSmallEmphasized = cjkStyle(family, FontWeight.Bold, 14.5.sp, 19.6.sp),
        labelLargeEmphasized = cjkStyle(family, FontWeight.Bold, 13.5.sp, 18.sp),
    )
}

val HermesTypography: Typography = hermesTypography(HermesFontFamilyMode.SystemSans)

/**
 * 面向聊天、代码块、宽表、状态横幅、悬浮气泡与引导卡的语义化排版样式集。
 * 所有计数与表格数字角色默认启用 `fontFeatureSettings = "tnum"`。
 */
@Immutable
data class HermesTextStyles(
    val topBarTitle: TextStyle,
    val topBarSubtitle: TextStyle,
    val drawerTitle: TextStyle,
    val emptyStageTitle: TextStyle,
    val messageBody: TextStyle,
    val messageBodyCompact: TextStyle,
    val messageMeta: TextStyle,
    val codeBlock: TextStyle,
    val codeComment: TextStyle,
    val codeLineNumber: TextStyle,
    val codeHeader: TextStyle,
    val inlineCode: TextStyle,
    val tableHeader: TextStyle,
    val tableCell: TextStyle,
    val tableNumericCell: TextStyle,
    val bannerTitle: TextStyle,
    val bannerBody: TextStyle,
    val chipLabel: TextStyle,
    val badgeTabular: TextStyle,
    val kpiValue: TextStyle,
    val coachTitle: TextStyle,
    val coachBody: TextStyle,
    val sectionHeader: TextStyle,
    val rowTitle: TextStyle,
    val rowSubtitle: TextStyle,
    val buttonLabel: TextStyle,
    val buttonSmallLabel: TextStyle,
)

/**
 * 生成响应当前 [readingSize] 与 [fontFamilyMode] 的 [HermesTextStyles]。
 * 消息正文使用 1.66x CJK+Latin 混排行高，代码块使用 1.54x 等宽行高，表格使用 1.42x 紧凑行高。
 */
fun hermesTextStyles(
    readingSize: HermesReadingSize = HermesReadingSize.Standard,
    fontFamilyMode: HermesFontFamilyMode = HermesFontFamilyMode.SystemSans,
): HermesTextStyles {
    val sans = fontFamilyMode.toFontFamily()
    val mono = FontFamily.Monospace
    val msgSp = readingSize.baseMessageSp
    val msgLineHeightSp = msgSp * 1.66f
    return HermesTextStyles(
        topBarTitle = cjkStyle(sans, FontWeight.SemiBold, 16.sp, 20.sp, letterSpacing = 0.1.sp),
        topBarSubtitle = cjkStyle(sans, FontWeight.Normal, 11.5.sp, 14.4.sp),
        drawerTitle = cjkStyle(sans, FontWeight.SemiBold, 20.sp, 25.sp),
        emptyStageTitle = cjkStyle(sans, FontWeight.SemiBold, 22.sp, 28.6.sp),
        messageBody = cjkStyle(sans, FontWeight.Normal, msgSp.sp, msgLineHeightSp.sp),
        messageBodyCompact = cjkStyle(sans, FontWeight.Normal, 13.5.sp, 20.3.sp),
        messageMeta = cjkStyle(sans, FontWeight.Medium, 11.5.sp, 15.5.sp, tabular = true),
        codeBlock = cjkStyle(mono, FontWeight.Normal, 11.8.sp, 18.2.sp),
        codeComment = cjkStyle(mono, FontWeight.Normal, 11.8.sp, 18.2.sp, fontStyle = FontStyle.Italic),
        codeLineNumber = cjkStyle(mono, FontWeight.Normal, 10.5.sp, 16.2.sp, tabular = true),
        codeHeader = cjkStyle(mono, FontWeight.SemiBold, 11.5.sp, 15.sp),
        inlineCode = cjkStyle(mono, FontWeight.Normal, 13.sp, 18.8.sp),
        tableHeader = cjkStyle(sans, FontWeight.SemiBold, 12.2.sp, 17.3.sp),
        tableCell = cjkStyle(sans, FontWeight.Normal, 12.2.sp, 17.3.sp),
        tableNumericCell = cjkStyle(sans, FontWeight.Normal, 12.2.sp, 17.3.sp, tabular = true),
        bannerTitle = cjkStyle(sans, FontWeight.SemiBold, 13.5.sp, 18.2.sp),
        bannerBody = cjkStyle(sans, FontWeight.Normal, 12.sp, 17.4.sp),
        chipLabel = cjkStyle(sans, FontWeight.SemiBold, 12.sp, 15.sp),
        badgeTabular = cjkStyle(sans, FontWeight.SemiBold, 11.sp, 14.3.sp, tabular = true),
        kpiValue = cjkStyle(sans, FontWeight.Bold, 19.sp, 23.8.sp, tabular = true),
        coachTitle = cjkStyle(sans, FontWeight.Bold, 14.5.sp, 19.6.sp),
        coachBody = cjkStyle(sans, FontWeight.Normal, 12.5.sp, 18.8.sp),
        sectionHeader = cjkStyle(sans, FontWeight.SemiBold, 12.sp, 16.sp),
        rowTitle = cjkStyle(sans, FontWeight.Medium, 14.5.sp, 20.sp),
        rowSubtitle = cjkStyle(sans, FontWeight.Normal, 12.sp, 16.8.sp),
        buttonLabel = cjkStyle(sans, FontWeight.SemiBold, 13.5.sp, 17.6.sp),
        buttonSmallLabel = cjkStyle(sans, FontWeight.SemiBold, 12.5.sp, 16.sp),
    )
}

val LocalHermesTextStyles = staticCompositionLocalOf { hermesTextStyles() }
