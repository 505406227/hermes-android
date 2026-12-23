package app.hermes.android.designsystem

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 布局密度三档（对齐原型 `.den-compact` / `.den-std` / `.den-roomy`）。 */
enum class HermesDensity(
    val tokenKey: String,
    val label: String,
) {
    Compact("compact", "紧凑"),
    Standard("std", "标准"),
    Roomy("roomy", "宽松"),
}

/** 聊天气泡形状三档（对齐原型 `.bshape-rounded` / `.bshape-square` / `.bshape-tail`）。 */
enum class HermesBubbleShapeStyle(
    val tokenKey: String,
    val label: String,
) {
    Rounded("rounded", "圆角"),
    Square("square", "微方"),
    Tail("tail", "带尾"),
}

/** 面向真机环境的窗口形态分级（360dp 窄屏 / 390dp 标准 / 430dp 大屏 / 横屏 / 分屏）。 */
enum class HermesWindowClass {
    Narrow360,
    Standard390,
    Large430,
    Landscape,
    SplitScreen,
}

@Immutable
data class HermesSpacing(
    val xxs: Dp = 2.dp,
    val xs: Dp = 4.dp,
    val tight: Dp = 6.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 12.dp,
    val lg: Dp = 16.dp,
    val xl: Dp = 20.dp,
    val xxl: Dp = 24.dp,
    val xxxl: Dp = 32.dp,
    val messageGap: Dp = 14.dp,
    val feedVertical: Dp = 16.dp,
    val feedHorizontal: Dp = 18.dp,
    val bubbleVertical: Dp = 11.dp,
    val bubbleHorizontal: Dp = 16.dp,
    val rowVertical: Dp = 12.dp,
    val rowHorizontal: Dp = 16.dp,
    val cardPadding: Dp = 14.dp,
    val drawerHorizontal: Dp = 14.dp,
    val segmentedGroupGap: Dp = 2.dp,
    val peekRailEndPadding: Dp = 16.dp,
    val coachClearance: Dp = 12.dp,
    val bubbleEdgeMargin: Dp = 10.dp,
)

@Immutable
data class HermesSizes(
    val minTouchTarget: Dp = 48.dp,
    val topBarHeight: Dp = 56.dp,
    val topBarCompactHeight: Dp = 40.dp,
    val iconButtonVisual: Dp = 44.dp,
    val iconButtonCompact: Dp = 36.dp,
    val iconCanvas: Dp = 24.dp,
    val iconStandard: Dp = 20.dp,
    val iconMedium: Dp = 17.dp,
    val iconSmall: Dp = 14.dp,
    val avatarXs: Dp = 16.dp,
    val avatarSm: Dp = 28.dp,
    val avatarMd: Dp = 38.dp,
    val searchBarHeight: Dp = 44.dp,
    val segmentedTabHeight: Dp = 38.dp,
    val segmentedControlHeight: Dp = 36.dp,
    val buttonHeight: Dp = 40.dp,
    val buttonSmallHeight: Dp = 32.dp,
    val switchWidth: Dp = 52.dp,
    val switchHeight: Dp = 32.dp,
    val listRowMinHeight: Dp = 56.dp,
    val drawerWidthFraction: Float = 0.86f,
    val drawerLandscapeMaxWidth: Dp = 340.dp,
    val sheetLandscapeMaxWidth: Dp = 480.dp,
    val sheetHandleWidth: Dp = 36.dp,
    val sheetHandleHeight: Dp = 4.dp,
    val coachCardWidth: Dp = 316.dp,
    val stickyTableFirstColMax: Dp = 122.dp,
    val bubbleStandbyEdgeWidth: Dp = 18.dp,
    val bubbleStandbyEdgeHeight: Dp = 56.dp,
    val bubbleDismissTarget: Dp = 56.dp,
    val bubbleDismissTargetCompact: Dp = 46.dp,
)

@Immutable
data class HermesRadii(
    val xs: Dp = 4.dp,
    val segmentedInner: Dp = 6.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 12.dp,
    val codeBlock: Dp = 14.dp,
    val card: Dp = 16.dp,
    val cardLarge: Dp = 18.dp,
    val emptyCard: Dp = 20.dp,
    val segmentedOuter: Dp = 22.dp,
    val bubble: Dp = 24.dp,
    val composer: Dp = 26.dp,
    val sheet: Dp = 28.dp,
    val drawer: Dp = 28.dp,
    val dialog: Dp = 28.dp,
    val pill: Dp = 999.dp,
    val userBubbleShape: RoundedCornerShape =
        RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomEnd = 6.dp, bottomStart = 22.dp),
    val botBubbleShape: RoundedCornerShape = RoundedCornerShape(22.dp),
) {
    /** 分组设置列表段圆角：首项顶部 22dp，末项底部 22dp，相邻项内侧 6dp。 */
    fun segmentedRowShape(
        index: Int,
        count: Int,
    ): RoundedCornerShape {
        val safeCount = count.coerceAtLeast(1)
        val safeIndex = index.coerceIn(0, safeCount - 1)
        val top = if (safeIndex == 0) segmentedOuter else segmentedInner
        val bottom = if (safeIndex == safeCount - 1) segmentedOuter else segmentedInner
        return RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom)
    }
}

@Immutable
data class HermesElevation(
    val none: Dp = 0.dp,
    val subtle: Dp = 1.dp,
    val card: Dp = 2.dp,
    val promptCard: Dp = 3.dp,
    val popover: Dp = 6.dp,
    val toast: Dp = 8.dp,
    val bubble: Dp = 10.dp,
    val coachCard: Dp = 12.dp,
    val drawer: Dp = 12.dp,
    val sheet: Dp = 12.dp,
    val dialog: Dp = 16.dp,
    val bubbleDragging: Dp = 18.dp,
)

@Immutable
data class HermesResponsiveMetrics(
    val viewportWidthDp: Int,
    val viewportHeightDp: Int,
    val safeTopDp: Dp,
    val navBarHeightDp: Dp,
    val cutoutLeftDp: Dp,
    val cutoutRightDp: Dp,
    val imeHeightDp: Dp,
    val fontScale: Float,
    val headScale: Float,
    val ctrlScale: Float,
    val isShortHeight: Boolean,
    val isLandscape: Boolean,
    val isSplitScreen: Boolean,
    val isFontScaled: Boolean,
    val isLargeFont: Boolean,
    val feedHorizontalPadding: Dp,
    val composerHorizontalPadding: Dp,
    val drawerWidth: Dp,
    val bubbleMaxWidth: Dp,
    val bubbleMaxHeight: Dp,
    val bubbleBodyMaxHeight: Dp,
    val promptDockMaxHeightFraction: Float,
)

@Immutable
data class HermesWindowProfile(
    val windowClass: HermesWindowClass,
    val metrics: HermesResponsiveMetrics,
)

@Immutable
data class HermesDimens(
    val spacing: HermesSpacing,
    val sizes: HermesSizes,
    val radii: HermesRadii,
    val elevation: HermesElevation,
    val density: HermesDensity,
    val bubbleShapeStyle: HermesBubbleShapeStyle,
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

fun hermesSpacing(
    density: HermesDensity = HermesDensity.Standard,
    windowClass: HermesWindowClass = HermesWindowClass.Standard390,
): HermesSpacing {
    val narrowFeedHorizontal = if (windowClass == HermesWindowClass.Narrow360) 14.dp else null
    return when (density) {
        HermesDensity.Compact ->
            HermesSpacing(
                messageGap = 9.dp,
                feedVertical = 12.dp,
                feedHorizontal = narrowFeedHorizontal ?: 14.dp,
                bubbleVertical = 8.dp,
                bubbleHorizontal = 13.dp,
                rowVertical = 9.dp,
                rowHorizontal = 14.dp,
            )
        HermesDensity.Standard ->
            HermesSpacing(
                messageGap = 14.dp,
                feedVertical = 16.dp,
                feedHorizontal = narrowFeedHorizontal ?: 18.dp,
                bubbleVertical = 11.dp,
                bubbleHorizontal = 16.dp,
                rowVertical = 12.dp,
                rowHorizontal = 16.dp,
            )
        HermesDensity.Roomy ->
            HermesSpacing(
                messageGap = 20.dp,
                feedVertical = 20.dp,
                feedHorizontal = narrowFeedHorizontal ?: 20.dp,
                bubbleVertical = 14.dp,
                bubbleHorizontal = 18.dp,
                rowVertical = 15.dp,
                rowHorizontal = 18.dp,
            )
    }
}

fun hermesRadii(bubbleShapeStyle: HermesBubbleShapeStyle = HermesBubbleShapeStyle.Rounded): HermesRadii =
    when (bubbleShapeStyle) {
        HermesBubbleShapeStyle.Rounded ->
            HermesRadii(
                userBubbleShape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomEnd = 6.dp, bottomStart = 22.dp),
                botBubbleShape = RoundedCornerShape(22.dp),
            )
        HermesBubbleShapeStyle.Square ->
            HermesRadii(
                userBubbleShape = RoundedCornerShape(12.dp),
                botBubbleShape = RoundedCornerShape(12.dp),
            )
        HermesBubbleShapeStyle.Tail ->
            HermesRadii(
                userBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 4.dp, bottomStart = 20.dp),
                botBubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 4.dp),
            )
    }

fun hermesDimens(
    density: HermesDensity = HermesDensity.Standard,
    bubbleShapeStyle: HermesBubbleShapeStyle = HermesBubbleShapeStyle.Rounded,
    windowClass: HermesWindowClass = HermesWindowClass.Standard390,
): HermesDimens =
    HermesDimens(
        spacing = hermesSpacing(density = density, windowClass = windowClass),
        sizes = HermesSizes(),
        radii = hermesRadii(bubbleShapeStyle = bubbleShapeStyle),
        elevation = HermesElevation(),
        density = density,
        bubbleShapeStyle = bubbleShapeStyle,
    )

/**
 * 计算实时视口对应的 [HermesWindowProfile]（对齐 `docs/design-system/03-motion-gestures-responsive.md` 与气泡 2/3 上限）。
 */
fun resolveHermesWindowProfile(
    widthDp: Int = 390,
    heightDp: Int = 844,
    fontScale: Float = 1.0f,
    isSplitScreen: Boolean = false,
    imeOpen: Boolean = false,
): HermesWindowProfile {
    val safeW = widthDp.coerceAtLeast(320)
    val safeH = heightDp.coerceAtLeast(320)
    val isLandscape = !isSplitScreen && safeW > safeH
    val isShortHeight = safeH <= 450 || (isSplitScreen && safeH < 500)

    val windowClass =
        when {
            isSplitScreen -> HermesWindowClass.SplitScreen
            isLandscape -> HermesWindowClass.Landscape
            safeW <= 375 -> HermesWindowClass.Narrow360
            safeW >= 412 -> HermesWindowClass.Large430
            else -> HermesWindowClass.Standard390
        }

    val safeTop =
        when {
            isLandscape -> 22.dp
            isSplitScreen -> 24.dp
            else -> 34.dp
        }
    val navBar =
        when {
            isLandscape -> 14.dp
            isSplitScreen -> 16.dp
            else -> 24.dp
        }
    val cutoutLeft = if (isLandscape) 28.dp else 0.dp
    val cutoutRight = if (isLandscape) 12.dp else 0.dp
    val imeH =
        when {
            isLandscape -> 132.dp
            isSplitScreen -> 140.dp
            else -> 214.dp
        }

    val curve = HermesFontScaleCurve.resolve(fontScale)
    val usableW = (safeW - cutoutLeft.value - cutoutRight.value - 20f).coerceAtLeast(220f)
    val usableH = (safeH - safeTop.value - (if (imeOpen) imeH.value else navBar.value) - 20f).coerceAtLeast(180f)
    val bubbleMaxW = floor(usableW * (2f / 3f)).coerceIn(140f, 264f).dp
    val bubbleMaxH = floor(usableH * (2f / 3f)).coerceAtLeast(110f).dp
    val bubbleBodyMaxH = max(52f, bubbleMaxH.value - 60f).dp

    val drawerWidth =
        if (isLandscape) {
            min(safeW * 0.86f, 340f).dp
        } else {
            (safeW * 0.86f).dp
        }

    val promptDockFraction =
        when {
            imeOpen -> 0.36f
            isShortHeight -> 0.50f
            else -> 0.48f
        }

    return HermesWindowProfile(
        windowClass = windowClass,
        metrics =
            HermesResponsiveMetrics(
                viewportWidthDp = safeW,
                viewportHeightDp = safeH,
                safeTopDp = safeTop,
                navBarHeightDp = navBar,
                cutoutLeftDp = cutoutLeft,
                cutoutRightDp = cutoutRight,
                imeHeightDp = imeH,
                fontScale = curve.fontScale,
                headScale = curve.headScale,
                ctrlScale = curve.ctrlScale,
                isShortHeight = isShortHeight,
                isLandscape = isLandscape,
                isSplitScreen = isSplitScreen,
                isFontScaled = curve.fontScale >= 1.10f,
                isLargeFont = curve.fontScale >= 1.25f,
                feedHorizontalPadding = if (windowClass == HermesWindowClass.Narrow360) 14.dp else 18.dp,
                composerHorizontalPadding = if (windowClass == HermesWindowClass.Narrow360) 10.dp else 14.dp,
                drawerWidth = drawerWidth,
                bubbleMaxWidth = bubbleMaxW,
                bubbleMaxHeight = bubbleMaxH,
                bubbleBodyMaxHeight = bubbleBodyMaxH,
                promptDockMaxHeightFraction = promptDockFraction,
            ),
    )
}

@Composable
fun rememberHermesWindowProfile(
    isSplitScreen: Boolean = false,
    imeOpen: Boolean = false,
): HermesWindowProfile {
    val size = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    // The current app window (including multi-window), not the physical screen.
    return remember(size, density, isSplitScreen, imeOpen) {
        resolveHermesWindowProfile(
            widthDp =
                with(density) {
                    size.width
                        .toDp()
                        .value
                        .roundToInt()
                },
            heightDp =
                with(density) {
                    size.height
                        .toDp()
                        .value
                        .roundToInt()
                },
            fontScale = density.fontScale,
            isSplitScreen = isSplitScreen,
            imeOpen = imeOpen,
        )
    }
}

val LocalHermesDimens = staticCompositionLocalOf { hermesDimens() }

val LocalHermesWindowProfile = staticCompositionLocalOf { resolveHermesWindowProfile() }
