package app.hermes.android.designsystem

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// =============================================================================
// 1. 核心组件状态模型与枚举（对齐 docs/design-system/02-components-and-states.md）
// =============================================================================

/**
 * Hermes Android 全量 16 态交互与弹性状态矩阵枚举。
 */
enum class HermesComponentState {
    Default,
    Pressed,
    Focused,
    Selected,
    Disabled,
    Loading,
    Error,
    Offline,
    WeakNetwork,
    NoPermission,
    AuthExpired,
    PartialSuccess,
    LongRunning,
    UserInterrupted,
    Empty,
    ReadOnly,
}

/**
 * 顶部状态横幅、卡片与文件扩展名徽标的 5 语义色阶。
 */
enum class HermesStateTone {
    Neutral,
    Warn,
    Error,
    Ok,
    Live,
}

@Immutable
data class HermesTonePalette(
    val container: Color,
    val onContainer: Color,
    val accent: Color,
    val border: Color,
    val badgeContainer: Color,
    val badgeContent: Color,
)

@Composable
fun resolveHermesStateTonePalette(tone: HermesStateTone): HermesTonePalette {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    return when (tone) {
        HermesStateTone.Neutral ->
            HermesTonePalette(
                container = semantic.offline.container,
                onContainer = semantic.offline.onContainer,
                accent = semantic.offline.accent,
                border = colors.outlineVariant,
                badgeContainer = colors.surfaceContainerLowest,
                badgeContent = colors.onSurface,
            )
        HermesStateTone.Warn ->
            HermesTonePalette(
                container = semantic.warningContainer,
                onContainer = semantic.onWarningContainer,
                accent = semantic.warning,
                border = Color.Transparent,
                badgeContainer = semantic.onWarningContainer.copy(alpha = 0.10f),
                badgeContent = semantic.onWarningContainer,
            )
        HermesStateTone.Error ->
            HermesTonePalette(
                container = semantic.dangerContainer,
                onContainer = semantic.onDangerContainer,
                accent = semantic.danger,
                border = Color.Transparent,
                badgeContainer = semantic.onDangerContainer.copy(alpha = 0.10f),
                badgeContent = semantic.onDangerContainer,
            )
        HermesStateTone.Ok ->
            HermesTonePalette(
                container = semantic.successContainer,
                onContainer = semantic.onSuccessContainer,
                accent = semantic.success,
                border = Color.Transparent,
                badgeContainer = semantic.onSuccessContainer.copy(alpha = 0.10f),
                badgeContent = semantic.onSuccessContainer,
            )
        HermesStateTone.Live ->
            HermesTonePalette(
                container = colors.primaryContainer,
                onContainer = colors.onPrimaryContainer,
                accent = colors.primary,
                border = Color.Transparent,
                badgeContainer = colors.surfaceContainerLowest,
                badgeContent = colors.primary,
            )
    }
}

@Immutable
data class HermesBannerAction(
    val label: String,
    val emphasized: Boolean = false,
    val destructive: Boolean = false,
    val enabled: Boolean = true,
    val icon: HermesIcon? = null,
    val onClick: () -> Unit,
)

enum class HermesBatchItemStatus {
    Succeeded,
    Failed,
    Retrying,
    Pending,
}

@Immutable
data class HermesPartialBatchItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val status: HermesBatchItemStatus,
    val statusLabel: String? = null,
)

/** 6 表情回应白名单（单用户每条消息仅允许单选，count == 1 时不显示数字）。 */
val HermesReactionWhitelist: List<String> = listOf("👍", "❤️", "🎉", "🤔", "👀", "👎")

@Immutable
data class HermesReactionSummary(
    val emoji: String,
    val count: Int,
    val selectedByMe: Boolean,
)

/** 4 区域独立壁纸隔离枚举（默认启用会话页 + 历史列表，最少保留 1 个启用区域）。 */
enum class HermesWallpaperArea(
    val tokenKey: String,
    val label: String,
) {
    Chat("chat", "会话页"),
    Messages("messages", "历史列表"),
    Workbench("workbench", "当前会话"),
    Settings("settings", "设置页"),
}

@Immutable
data class HermesWallpaperAreasState(
    val chat: Boolean = true,
    val messages: Boolean = true,
    val workbench: Boolean = false,
    val settings: Boolean = false,
) {
    fun isEnabled(area: HermesWallpaperArea): Boolean =
        when (area) {
            HermesWallpaperArea.Chat -> chat
            HermesWallpaperArea.Messages -> messages
            HermesWallpaperArea.Workbench -> workbench
            HermesWallpaperArea.Settings -> settings
        }

    val activeCount: Int
        get() = listOf(chat, messages, workbench, settings).count { it }

    /** 切换指定区域开关；若为最后一个开启区域则返回 `null`（UI 提示「至少保留 1 个显示区域」）。 */
    fun toggleOrNull(area: HermesWallpaperArea): HermesWallpaperAreasState? {
        if (isEnabled(area) && activeCount <= 1) return null
        return when (area) {
            HermesWallpaperArea.Chat -> copy(chat = !chat)
            HermesWallpaperArea.Messages -> copy(messages = !messages)
            HermesWallpaperArea.Workbench -> copy(workbench = !workbench)
            HermesWallpaperArea.Settings -> copy(settings = !settings)
        }
    }
}

/**
 * 使用模式枚举（D-04 已拍板：中文文案统一为「标准 / 极简」，对齐生产 1.0.8 `MobileNavigation.kt`）。
 */
enum class HermesUsageMode(
    val id: String,
    val label: String,
    val fullTitle: String,
) {
    Standard("standard", "标准", "标准模式"),
    Minimal("minimal", "极简", "极简模式"),
}

/**
 * 首次配置向导（2 步纯功能流，D-06 已拍板：移除原第 3 步设备权限开关，设备权限留在设置与前台按需申请）。
 */
enum class HermesSetupWizardStep(
    val stepNumber: Int,
    val totalSteps: Int,
    val title: String,
    val primaryActionLabel: String,
) {
    ConnectionAndModel(1, 2, "Hermes", "下一步"),
    BotAndAppearance(2, 2, "默认 Bot 与外观", "开始使用"),
}

/** 8 项渐进式功能提示注册表（对齐 `docs/design-system/02-components-and-states.md` 四层引导规范）。 */
enum class HermesOnboardingTipId(
    val key: String,
    val title: String,
    val triggerWhen: String,
    val requiresStandardMode: Boolean,
) {
    Approval("tip_approval", "每步操作先给你确认", "首次收到操作确认或提问时", false),
    InlineRewrite("tip_inline_rewrite", "直接在这里改完重发", "首次点击自己消息下的「编辑」时", true),
    RunningQueue("tip_running_queue", "回复中可以先排队", "首次出现待发卡片时", false),
    SlashBtw("tip_slash_btw", "用 /btw 随手插问", "首次输入 / 打开快捷命令时", true),
    RightDrawer("tip_right_drawer", "左滑查看「当前会话」", "首次看到子代理进度条时", true),
    UnreadDrag("tip_unread_drag", "拖走未读数字标已读", "首次在「历史」看到未读数字时", false),
    GroupMention("tip_group_mention", "@ 指定 Bot 发言", "首次进入群聊时", true),
    BubbleGestures("tip_bubble_gestures", "轻点回复 · 甩边收起", "首次打开悬浮气泡时", true),
}

// =============================================================================
// 2. 基础触控图标钮、顶栏与分段控制器
// =============================================================================

/**
 * 统一满足 `>= 48dp` 最小触控热区的 Hermes 图标按钮。
 */
@Composable
fun HermesIconTouchButton(
    icon: HermesIcon,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selected: Boolean = false,
    tint: Color = Color.Unspecified,
    iconSize: Dp = icon.defaultSize.dp,
    badgeDot: Boolean = false,
) {
    val colors = HermesDesign.colors
    val sizes = HermesDesign.dimens.sizes
    val reducedMotion = rememberHermesReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled && !reducedMotion) 0.92f else 1f,
        animationSpec = HermesDesign.motion.tweenOrSnap(HermesMotionTokens.Durations.IconPressMs),
        label = "hermesIconTouchScale",
    )

    Box(
        modifier =
            modifier
                .defaultMinSize(minWidth = sizes.minTouchTarget, minHeight = sizes.minTouchTarget)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }.clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ).semantics {
                    this.contentDescription = contentDescription
                    this.role = Role.Button
                    if (selected) this.selected = true
                },
        contentAlignment = Alignment.Center,
    ) {
        HermesIconGlyph(
            icon = icon,
            contentDescription = null,
            size = iconSize,
            tint = tint,
            enabled = enabled,
            selected = selected,
        )
        if (badgeDot) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 8.dp, end = 8.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(colors.primary),
            )
        }
    }
}

/**
 * 对称三栏 M3 Expressive 顶栏：
 * - 空新会话（`isFreshNewChat = true`）自动隐藏右侧 `+` 新建按钮；
 * - 零右抽屉按钮（右抽屉「当前会话」严格通过边缘左滑唤出）；
 * - 标题截断（`> 20` 字或真实排版溢出）时允许轻点触发 `onPeekFullTitle` 查看完整标题；
 * - 横屏模式下标题与副标题自动转为单行横向排布以释放垂直阅读空间。
 */
@Composable
fun HermesTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    statusText: String? = null,
    statusIsWarning: Boolean = false,
    scrolled: Boolean = false,
    isFreshNewChat: Boolean = false,
    hasUnreadBadge: Boolean = false,
    onOpenLeftDrawer: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onNewChat: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    onPeekFullTitle: ((String) -> Unit)? = null,
    subtitleLeading: (@Composable () -> Unit)? = null,
    trailingExtra: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val styles = HermesDesign.textStyles
    val sizes = HermesDesign.dimens.sizes
    val profile = HermesDesign.windowProfile
    val compactHeight = profile.metrics.isShortHeight
    val isLandscape = profile.metrics.isLandscape

    val containerColor by animateColorAsState(
        targetValue = if (scrolled) colors.surfaceContainerLow else colors.surface,
        animationSpec = HermesDesign.motion.tweenOrSnap(HermesMotionTokens.Durations.TopBarScrollMs),
        label = "hermesTopBarContainer",
    )

    val showNewChat = !isFreshNewChat && onNewChat != null
    val rightActionCount = (if (showNewChat) 1 else 0) + (if (onMore != null) 1 else 0)
    val symmetricSideMinWidth =
        if (profile.windowClass == HermesWindowClass.Narrow360 && rightActionCount <= 1) {
            sizes.minTouchTarget
        } else if (rightActionCount >= 2 || trailingExtra != null) {
            sizes.minTouchTarget * 2
        } else {
            sizes.minTouchTarget
        }

    var textOverflowed by remember(title) { mutableStateOf(false) }
    val displayTitle = title.ifBlank { "新会话" }
    val titlePeekable = onPeekFullTitle != null && (textOverflowed || displayTitle.length > 20)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .background(containerColor),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .heightIn(min = if (compactHeight) 44.dp else sizes.topBarHeight)
                    .padding(horizontal = if (profile.windowClass == HermesWindowClass.Narrow360) 6.dp else 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 左区：与右区对称保底宽度，保证标题对齐屏幕中线
            Box(
                modifier = Modifier.widthIn(min = symmetricSideMinWidth),
                contentAlignment = Alignment.CenterStart,
            ) {
                when {
                    onBack != null ->
                        HermesIconTouchButton(
                            icon = HermesIcon.Back,
                            contentDescription = "返回",
                            onClick = onBack,
                        )
                    onOpenLeftDrawer != null ->
                        HermesIconTouchButton(
                            icon = HermesIcon.Menu,
                            contentDescription = "打开历史",
                            badgeDot = hasUnreadBadge,
                            onClick = onOpenLeftDrawer,
                        )
                }
            }

            // 中区：居中标题 + 副标题（Bot 名称可省略，状态文保留完整）
            val centerModifier = Modifier.weight(1f).padding(horizontal = 4.dp)
            val titleClickable =
                if (titlePeekable) {
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "查看完整标题",
                            onClick = { onPeekFullTitle(displayTitle) },
                        ).padding(horizontal = 4.dp, vertical = 2.dp)
                } else {
                    Modifier
                }

            val hasSubRow = !subtitle.isNullOrBlank() || !statusText.isNullOrBlank()
            if (isLandscape && hasSubRow) {
                Row(
                    modifier = centerModifier,
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = displayTitle,
                        style = styles.topBarTitle,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { textOverflowed = it.hasVisualOverflow },
                        modifier = Modifier.weight(1f, fill = false).then(titleClickable),
                    )
                    HermesTopBarSubtitleRow(
                        subtitle = subtitle,
                        statusText = statusText,
                        statusIsWarning = statusIsWarning,
                        statusColor = if (statusIsWarning) semantic.warning else colors.primary,
                        leading = subtitleLeading,
                    )
                }
            } else {
                Column(
                    modifier = centerModifier,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = displayTitle,
                        style = styles.topBarTitle,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        onTextLayout = { textOverflowed = it.hasVisualOverflow },
                        modifier = titleClickable,
                    )
                    if (hasSubRow) {
                        Spacer(Modifier.height(1.dp))
                        HermesTopBarSubtitleRow(
                            subtitle = subtitle,
                            statusText = statusText,
                            statusIsWarning = statusIsWarning,
                            statusColor = if (statusIsWarning) semantic.warning else colors.primary,
                            leading = subtitleLeading,
                        )
                    }
                }
            }

            // 右区：仅「新建会话 +」（空态隐藏）与「更多 ⋮」，严禁放置右抽屉按钮
            Row(
                modifier = Modifier.widthIn(min = symmetricSideMinWidth),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                trailingExtra?.invoke(this)
                if (showNewChat) {
                    HermesIconTouchButton(
                        icon = HermesIcon.Plus,
                        contentDescription = "新建会话",
                        onClick = { onNewChat() },
                    )
                }
                if (onMore != null) {
                    HermesIconTouchButton(
                        icon = HermesIcon.More,
                        contentDescription = "更多",
                        onClick = onMore,
                    )
                }
            }
        }
        if (scrolled) {
            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
        }
    }
}

@Composable
private fun HermesTopBarSubtitleRow(
    subtitle: String?,
    statusText: String?,
    statusIsWarning: Boolean,
    statusColor: Color,
    leading: (@Composable () -> Unit)?,
) {
    val colors = HermesDesign.colors
    val styles = HermesDesign.textStyles
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = styles.topBarSubtitle,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (!statusText.isNullOrBlank()) {
            Box(
                modifier =
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(statusColor),
            )
            Text(
                text = statusText,
                style = styles.topBarSubtitle.copy(fontWeight = if (statusIsWarning) FontWeight.SemiBold else FontWeight.Medium),
                color = statusColor,
                maxLines = 1,
            )
        }
    }
}

/**
 * 胶囊分段控制器（对齐原型 `.m3-seg`）：
 * - 外轨 `surfaceContainer`，选中项抬升为 `surface` + 微投影；
 * - 触控热区满足 `>= 48dp` 垂直最小高；
 * - 大字号（`fontScale >= 1.15x`）自动启用圆角 `22dp` 并允许标签折行防裁切。
 */
@Composable
fun HermesSegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (options.isEmpty()) return
    val colors = HermesDesign.colors
    val styles = HermesDesign.textStyles
    val dimens = HermesDesign.dimens
    val isFontScaled = HermesDesign.windowProfile.metrics.isFontScaled
    val trackShape = if (isFontScaled) RoundedCornerShape(dimens.radii.segmentedOuter) else CircleShape
    val itemShape = if (isFontScaled) RoundedCornerShape(18.dp) else CircleShape
    val safeSelected = selectedIndex.coerceIn(0, options.lastIndex)

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = dimens.sizes.minTouchTarget)
                .clip(trackShape)
                .background(colors.surfaceContainer, trackShape)
                .padding(dimens.spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, label ->
            val isSelected = index == safeSelected
            val bgColor by animateColorAsState(
                targetValue = if (isSelected) colors.surface else Color.Transparent,
                animationSpec = HermesDesign.motion.tweenOrSnap(HermesMotionTokens.Durations.StateHoverMs),
                label = "hermesSegBg",
            )
            val contentColor by animateColorAsState(
                targetValue =
                    when {
                        !enabled -> colors.onSurfaceVariant.copy(alpha = 0.42f)
                        isSelected -> colors.onSurface
                        else -> colors.onSurfaceVariant
                    },
                animationSpec = HermesDesign.motion.tweenOrSnap(HermesMotionTokens.Durations.StateHoverMs),
                label = "hermesSegText",
            )
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .then(
                            if (isSelected && enabled) {
                                Modifier.shadow(elevation = dimens.elevation.subtle, shape = itemShape, clip = false)
                            } else {
                                Modifier
                            },
                        ).clip(itemShape)
                        .background(bgColor, itemShape)
                        .selectable(
                            selected = isSelected,
                            enabled = enabled,
                            role = Role.Tab,
                            onClick = { onSelect(index) },
                        ).padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = styles.buttonSmallLabel,
                    color = contentColor,
                    textAlign = TextAlign.Center,
                    maxLines = if (isFontScaled) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// =============================================================================
// 3. 弹性界面状态组件（12 态核心容器）
// =============================================================================

/**
 * 克制顶部/内联状态横幅（支持 `Neutral / Warn / Error / Ok / Live` 5 色阶，360dp & 1.45x 折行安全）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HermesStateBanner(
    title: String,
    tone: HermesStateTone,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    badgeText: String? = null,
    icon: HermesIcon? = null,
    showLivePulseDot: Boolean = false,
    actions: List<HermesBannerAction> = emptyList(),
    extraContent: (@Composable () -> Unit)? = null,
) {
    val palette = resolveHermesStateTonePalette(tone)
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles
    val shape = RoundedCornerShape(dimens.radii.card)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(palette.container, shape)
                .then(
                    if (palette.border != Color.Transparent) {
                        Modifier.border(1.dp, palette.border, shape)
                    } else {
                        Modifier
                    },
                ).padding(horizontal = dimens.spacing.md, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(dimens.spacing.sm),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.Top,
        ) {
            when {
                showLivePulseDot ->
                    HermesLivePulseDot(
                        color = palette.accent,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                icon != null ->
                    HermesIconGlyph(
                        icon = icon,
                        contentDescription = null,
                        size = dimens.sizes.iconMedium,
                        tint = palette.onContainer,
                        modifier = Modifier.padding(top = 1.dp),
                    )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = title,
                        style = styles.bannerTitle,
                        color = palette.onContainer,
                    )
                    if (!badgeText.isNullOrBlank()) {
                        Box(
                            modifier =
                                Modifier
                                    .clip(CircleShape)
                                    .background(palette.badgeContainer, CircleShape)
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = badgeText,
                                style = styles.badgeTabular,
                                color = palette.badgeContent,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = styles.bannerBody,
                        color = palette.onContainer.copy(alpha = 0.88f),
                    )
                }
            }
        }

        extraContent?.invoke()

        if (actions.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                actions.forEach { action ->
                    HermesBannerActionChip(action = action, tone = tone, palette = palette)
                }
            }
        }
    }
}

@Composable
private fun HermesBannerActionChip(
    action: HermesBannerAction,
    tone: HermesStateTone,
    palette: HermesTonePalette,
) {
    val colors = HermesDesign.colors
    val styles = HermesDesign.textStyles
    val bgColor =
        when {
            action.destructive -> colors.surfaceContainerLowest
            action.emphasized -> colors.primary
            tone == HermesStateTone.Neutral -> colors.surfaceContainer
            else -> palette.onContainer.copy(alpha = 0.10f)
        }
    val fgColor =
        when {
            action.destructive -> HermesDesign.semanticColors.danger
            action.emphasized -> colors.onPrimary
            tone == HermesStateTone.Neutral -> colors.onSurface
            else -> palette.onContainer
        }

    // 视觉紧凑胶囊，外层确保触控高度 >= 48dp 防止窄屏误触
    Box(
        modifier =
            Modifier
                .defaultMinSize(minHeight = HermesDesign.dimens.sizes.minTouchTarget)
                .clickable(
                    enabled = action.enabled,
                    role = Role.Button,
                    onClick = action.onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier =
                Modifier
                    .graphicsLayer { alpha = if (action.enabled) 1f else 0.48f }
                    .heightIn(min = 32.dp)
                    .clip(CircleShape)
                    .background(bgColor, CircleShape)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (action.icon != null) {
                HermesIconGlyph(
                    icon = action.icon,
                    contentDescription = null,
                    size = HermesDesign.dimens.sizes.iconSmall,
                    tint = fgColor,
                    enabled = action.enabled,
                )
            }
            Text(
                text = action.label,
                style = styles.buttonSmallLabel,
                color = fgColor,
            )
        }
    }
}

@Composable
private fun HermesLivePulseDot(
    color: Color,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = rememberHermesReducedMotion()
    val pulseAlpha: Float =
        if (reducedMotion) {
            1f
        } else {
            val transition = rememberInfiniteTransition(label = "hermesLiveDot")
            val animated by transition.animateFloat(
                initialValue = 1f,
                targetValue = 0.35f,
                animationSpec =
                    infiniteRepeatable(
                        animation =
                            tween(
                                durationMillis = HermesMotionTokens.Durations.LiveDotPulseMs / 2,
                                easing = HermesMotionTokens.Easings.FastOutSlowIn,
                            ),
                        repeatMode = RepeatMode.Reverse,
                    ),
                label = "hermesLiveDotAlpha",
            )
            animated
        }
    Box(
        modifier =
            modifier
                .size(7.dp)
                .graphicsLayer { alpha = pulseAlpha }
                .clip(CircleShape)
                .background(color),
    )
}

/**
 * 骨架屏闪烁占位（`1450ms` 线性扫光，`LocalHermesReducedMotion = true` 自动退化为静态表面色）。
 */
@Composable
fun HermesSkeletonShimmer(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 8.dp,
) {
    val colors = HermesDesign.colors
    val reducedMotion = rememberHermesReducedMotion()
    val shape = RoundedCornerShape(cornerRadius)

    if (reducedMotion) {
        Box(
            modifier =
                modifier
                    .clip(shape)
                    .background(colors.surfaceContainer, shape),
        )
        return
    }

    val transition = rememberInfiniteTransition(label = "hermesShimmer")
    val shift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1000f,
        animationSpec = HermesMotionTokens.ShimmerMotion.infiniteSweepSpec(),
        label = "hermesShimmerShift",
    )
    val brush =
        Brush.linearGradient(
            colors =
                listOf(
                    colors.surfaceContainer,
                    colors.surfaceContainerHigh,
                    colors.surfaceContainer,
                ),
            start = Offset(shift - 300f, 0f),
            end = Offset(shift, 0f),
        )
    Box(
        modifier =
            modifier
                .clip(shape)
                .background(brush = brush, shape = shape),
    )
}

/**
 * 统一空态卡片（对齐 `.sl-empty-card`，覆盖空历史、空群聊、空产物、空统计与首次使用兜底）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HermesEmptyState(
    icon: HermesIcon,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    primaryAction: HermesBannerAction? = null,
    secondaryAction: HermesBannerAction? = null,
) {
    val colors = HermesDesign.colors
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles
    val shape = RoundedCornerShape(dimens.radii.emptyCard)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surfaceContainerLow, shape)
                .padding(horizontal = dimens.spacing.lg, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(dimens.spacing.sm),
    ) {
        Box(
            modifier =
                Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            HermesIconGlyph(
                icon = icon,
                contentDescription = null,
                size = dimens.sizes.iconStandard,
                tint = colors.primary,
            )
        }
        Text(
            text = title,
            style = styles.rowTitle.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurface,
            textAlign = TextAlign.Center,
        )
        Text(
            text = description,
            style = styles.bannerBody,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 260.dp),
        )
        if (primaryAction != null || secondaryAction != null) {
            Spacer(Modifier.height(2.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(dimens.spacing.sm, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(dimens.spacing.sm),
            ) {
                val neutralPalette = resolveHermesStateTonePalette(HermesStateTone.Neutral)
                primaryAction?.let {
                    HermesBannerActionChip(
                        action = it.copy(emphasized = true),
                        tone = HermesStateTone.Neutral,
                        palette = neutralPalette,
                    )
                }
                secondaryAction?.let {
                    HermesBannerActionChip(
                        action = it,
                        tone = HermesStateTone.Neutral,
                        palette = neutralPalette,
                    )
                }
            }
        }
    }
}

/**
 * 部分成功分项重试卡片（多附件 / 多 Bot 局部失败：仅重试失败项，绝不重传或重复触发已成功项）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HermesPartialBatchCard(
    title: String,
    items: List<HermesPartialBatchItem>,
    onRetryItem: (HermesPartialBatchItem) -> Unit,
    onRetryAllFailed: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = "已成功的项目无需重传，可仅重试失败项。",
    retryingBatch: Boolean = false,
    onIgnoreFailed: (() -> Unit)? = null,
) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles

    val succeededCount = items.count { it.status == HermesBatchItemStatus.Succeeded }
    val failedCount = items.count { it.status == HermesBatchItemStatus.Failed }
    val allSucceeded = items.isNotEmpty() && succeededCount == items.size
    val cardTone = if (allSucceeded) HermesStateTone.Ok else HermesStateTone.Neutral
    val palette = resolveHermesStateTonePalette(cardTone)
    val shape = RoundedCornerShape(dimens.radii.cardLarge)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(if (allSucceeded) palette.container else colors.surfaceContainerLow, shape)
                .border(
                    width = 1.dp,
                    color = if (allSucceeded) Color.Transparent else colors.outlineVariant,
                    shape = shape,
                ).padding(horizontal = 13.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HermesIconGlyph(
                icon = if (allSucceeded) HermesIcon.Check else HermesIcon.Folder,
                contentDescription = null,
                size = dimens.sizes.iconMedium,
                tint = if (allSucceeded) palette.onContainer else colors.onSurface,
            )
            Text(
                text = title,
                style = styles.bannerTitle,
                color = if (allSucceeded) palette.onContainer else colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(palette.badgeContainer, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "$succeededCount/${items.size}",
                    style = styles.badgeTabular,
                    color = palette.badgeContent,
                )
            }
        }

        if (!allSucceeded && !subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = styles.bannerBody,
                color = colors.onSurfaceVariant,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(dimens.spacing.tight)) {
            items.forEach { item ->
                val isFailed = item.status == HermesBatchItemStatus.Failed
                val rowShape = RoundedCornerShape(dimens.radii.md)
                val dotColor =
                    when (item.status) {
                        HermesBatchItemStatus.Succeeded -> semantic.success
                        HermesBatchItemStatus.Failed -> semantic.danger
                        HermesBatchItemStatus.Retrying -> colors.primary
                        HermesBatchItemStatus.Pending -> colors.outline
                    }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(rowShape)
                            .background(if (isFailed) colors.surface else colors.surfaceContainerLowest, rowShape)
                            .border(
                                width = 1.dp,
                                color = if (isFailed) semantic.danger else colors.outlineVariant,
                                shape = rowShape,
                            ).padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        HermesMiddleEllipsisText(
                            filename = item.title,
                            style = styles.bannerBody.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurface,
                            maxDisplayWeight = 24f,
                        )
                        Text(
                            text = item.subtitle,
                            style = styles.messageMeta,
                            color = if (isFailed) semantic.danger else colors.onSurfaceVariant,
                        )
                    }
                    if (isFailed) {
                        HermesBannerActionChip(
                            action =
                                HermesBannerAction(
                                    label = "重试",
                                    destructive = true,
                                    onClick = { onRetryItem(item) },
                                ),
                            tone = HermesStateTone.Error,
                            palette = resolveHermesStateTonePalette(HermesStateTone.Error),
                        )
                    } else {
                        val pillBg =
                            when (item.status) {
                                HermesBatchItemStatus.Succeeded -> semantic.successContainer
                                HermesBatchItemStatus.Retrying -> colors.primaryContainer
                                else -> colors.surfaceContainerHigh
                            }
                        val pillFg =
                            when (item.status) {
                                HermesBatchItemStatus.Succeeded -> semantic.onSuccessContainer
                                HermesBatchItemStatus.Retrying -> colors.onPrimaryContainer
                                else -> colors.onSurfaceVariant
                            }
                        val defaultStatus =
                            when (item.status) {
                                HermesBatchItemStatus.Succeeded -> "已完成"
                                HermesBatchItemStatus.Retrying -> "重试中…"
                                HermesBatchItemStatus.Pending -> "等待中"
                                HermesBatchItemStatus.Failed -> "失败"
                            }
                        Box(
                            modifier =
                                Modifier
                                    .clip(CircleShape)
                                    .background(pillBg, CircleShape)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = item.statusLabel ?: defaultStatus,
                                style = styles.badgeTabular,
                                color = pillFg,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        if (!allSucceeded && failedCount > 0) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesBannerActionChip(
                    action =
                        HermesBannerAction(
                            label = if (retryingBatch) "正在重试失败项…" else "仅重试失败项（$failedCount）",
                            emphasized = true,
                            enabled = !retryingBatch,
                            icon = HermesIcon.Refresh,
                            onClick = onRetryAllFailed,
                        ),
                    tone = HermesStateTone.Neutral,
                    palette = palette,
                )
                if (onIgnoreFailed != null) {
                    HermesBannerActionChip(
                        action =
                            HermesBannerAction(
                                label = "忽略失败项继续",
                                onClick = onIgnoreFailed,
                            ),
                        tone = HermesStateTone.Neutral,
                        palette = palette,
                    )
                }
            }
        }
    }
}

/** 将秒数格式化为等宽中文耗时（如 `12 分 48 秒` 或 `1 小时 02 分 15 秒`）。 */
fun formatHermesElapsedChinese(elapsedSeconds: Long): String {
    val s = elapsedSeconds.coerceAtLeast(0L)
    val h = s / 3600L
    val m = (s % 3600L) / 60L
    val r = s % 60L
    val rStr = r.toString().padStart(2, '0')
    return if (h > 0L) {
        val mStr = m.toString().padStart(2, '0')
        "$h 小时 $mStr 分 $rStr 秒"
    } else {
        "$m 分 $rStr 秒"
    }
}

/**
 * 长时运行顶部状态头（实时计时、不劫持用户上翻阅读位置，支持一键转悬浮气泡与查看进度）。
 */
@Composable
fun HermesLongRunningHeader(
    elapsedSeconds: Long,
    stepCurrent: Int,
    stepTotal: Int,
    activeSubagentCount: Int,
    onSwitchToBubble: () -> Unit,
    onOpenProgress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val subText =
        buildString {
            append("步骤 $stepCurrent/$stepTotal")
            if (activeSubagentCount > 0) append(" · $activeSubagentCount 个子任务进行中")
            append(" · 可自由上翻阅读")
        }
    HermesStateBanner(
        title = "任务持续运行中",
        subtitle = subText,
        badgeText = formatHermesElapsedChinese(elapsedSeconds),
        tone = HermesStateTone.Live,
        showLivePulseDot = true,
        actions =
            listOf(
                HermesBannerAction(
                    label = "转悬浮气泡",
                    emphasized = true,
                    icon = HermesIcon.Spark,
                    onClick = onSwitchToBubble,
                ),
                HermesBannerAction(
                    label = "查看进度",
                    onClick = onOpenProgress,
                ),
            ),
        modifier = modifier,
    )
}

/**
 * 用户主动中断后的底部恢复条（保留已生成正文，支持继续/重新生成，及 R04 手机操作已停止与远端核对卡）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HermesStoppedReplyFooter(
    onContinue: () -> Unit,
    onRegenerate: () -> Unit,
    modifier: Modifier = Modifier,
    continuing: Boolean = false,
    regenerating: Boolean = false,
    stoppedPhoneActionName: String? = null,
    remoteChecked: Boolean = false,
    remoteChecking: Boolean = false,
    onCheckRemoteState: (() -> Unit)? = null,
) {
    val colors = HermesDesign.colors
    val styles = HermesDesign.textStyles
    val neutralPalette = resolveHermesStateTonePalette(HermesStateTone.Neutral)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(colors.surfaceContainerHigh, CircleShape)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesIconGlyph(
                    icon = HermesIcon.Stop,
                    contentDescription = null,
                    size = HermesDesign.dimens.sizes.iconSmall,
                    tint = colors.onSurfaceVariant,
                )
                Text(
                    text = "已停止生成",
                    style = styles.badgeTabular,
                    color = colors.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                HermesBannerActionChip(
                    action =
                        HermesBannerAction(
                            label = if (continuing) "正在继续…" else "继续",
                            emphasized = true,
                            enabled = !continuing && !regenerating,
                            icon = HermesIcon.Play,
                            onClick = onContinue,
                        ),
                    tone = HermesStateTone.Neutral,
                    palette = neutralPalette,
                )
                HermesBannerActionChip(
                    action =
                        HermesBannerAction(
                            label = "重新生成",
                            enabled = !continuing && !regenerating,
                            icon = HermesIcon.Refresh,
                            onClick = onRegenerate,
                        ),
                    tone = HermesStateTone.Neutral,
                    palette = neutralPalette,
                )
            }
        }

        if (!stoppedPhoneActionName.isNullOrBlank()) {
            HermesStateBanner(
                title = if (remoteChecked) "远端任务已确认停止" else "本机手机操作已停止",
                subtitle =
                    if (remoteChecked) {
                        "已收到回执确认，本机与远端均无遗留写入；暂停的待发消息仍保留供你核对。"
                    } else {
                        "已阻断「$stoppedPhoneActionName」后续动作；已交给系统的动作无法撤回，远端状态可另行核对。"
                    },
                tone = if (remoteChecked) HermesStateTone.Ok else HermesStateTone.Warn,
                icon = if (remoteChecked) HermesIcon.Check else HermesIcon.Shield,
                actions =
                    if (!remoteChecked && onCheckRemoteState != null) {
                        listOf(
                            HermesBannerAction(
                                label = if (remoteChecking) "正在核对…" else "核对远端状态",
                                enabled = !remoteChecking,
                                icon = HermesIcon.Refresh,
                                onClick = onCheckRemoteState,
                            ),
                        )
                    } else {
                        emptyList()
                    },
            )
        }
    }
}

// =============================================================================
// 4. 隐式滚动 Peek 轨道与极端内容渲染器
// =============================================================================

/**
 * 零可见滚动条的隐式横向 Peek 容器（对齐 `HermesPeekPolicy` 10 条规范）：
 * - 绝不绘制滚动条与左右箭头；
 * - 末尾强制保留 `16.dp` 留白确保末项完整可达；
 * - 内容超出时由容器边界自然裁切下一项 15%–30% 提示可横向滑动。
 */
@Composable
fun HermesPeekHorizontalRow(
    modifier: Modifier = Modifier,
    itemSpacing: Dp = HermesDesign.dimens.spacing.sm,
    contentPadding: PaddingValues =
        PaddingValues(
            start = HermesDesign.dimens.spacing.lg,
            end = HermesPeekPolicy.Default.trailingEndPadding,
        ),
    content: @Composable RowScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(itemSpacing),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

private val HermesCompoundExtensions: List<String> =
    listOf(
        ".tar.gz",
        ".tar.bz2",
        ".tar.xz",
        ".tar.zst",
        ".log.gz",
        ".sql.gz",
        ".apk.idsig",
        ".min.js",
        ".min.css",
        ".d.ts",
    )

private val HermesSimpleExtRegex = Regex("^\\.[a-zA-Z0-9]{1,8}$")

@Immutable
data class HermesFilenameParts(
    val stem: String,
    val extension: String,
)

/** 拆分文件名主干与扩展名，优先识别 `.tar.gz` / `.log.gz` / `.min.js` 等复合扩展名。 */
fun splitHermesFilename(name: String): HermesFilenameParts {
    val raw = name.trim()
    val low = raw.lowercase()
    for (ce in HermesCompoundExtensions) {
        if (low.length > ce.length && low.endsWith(ce)) {
            return HermesFilenameParts(
                stem = raw.substring(0, raw.length - ce.length),
                extension = raw.substring(raw.length - ce.length),
            )
        }
    }
    val dot = raw.lastIndexOf('.')
    if (dot > 0 && dot < raw.length - 1) {
        val ext = raw.substring(dot)
        if (HermesSimpleExtRegex.matches(ext)) {
            return HermesFilenameParts(stem = raw.substring(0, dot), extension = ext)
        }
    }
    return HermesFilenameParts(stem = raw, extension = "")
}

private fun hermesCharDisplayWeight(ch: Char): Float {
    val code = ch.code
    val isWide =
        code in 0x2E80..0x9FFF ||
            code in 0xAC00..0xD7AF ||
            code in 0xF900..0xFAFF ||
            code in 0xFF00..0xFFEF
    return if (isWide) 1.75f else 1.0f
}

private fun hermesWeightedLength(text: String): Float {
    var total = 0f
    for (ch in text) total += hermesCharDisplayWeight(ch)
    return total
}

/**
 * 中间省略文件名格式化（60% 头部 + `…` + 40% 尾部 + 100% 完整保留 `.xlsx` / `.tar.gz` 等扩展名）。
 */
fun formatHermesMiddleEllipsisFilename(
    filename: String,
    maxDisplayWeight: Float = 26f,
): String {
    val raw = filename.trim()
    val limit = max(10f, maxDisplayWeight)
    if (raw.isEmpty() || hermesWeightedLength(raw) <= limit) return raw

    val parts = splitHermesFilename(raw)
    val stem = parts.stem
    val ext = parts.extension
    val avail = limit - hermesWeightedLength(ext) - 1.2f

    if (avail <= 3f) {
        val tiny = StringBuilder()
        var w = 0f
        val cap = max(2f, avail)
        for (ch in stem) {
            val cw = hermesCharDisplayWeight(ch)
            if (w + cw > cap) break
            tiny.append(ch)
            w += cw
        }
        val prefix = if (tiny.isNotEmpty()) tiny.toString() else stem.take(1)
        return "$prefix…$ext"
    }

    val headBudget = avail * 0.60f
    val tailBudget = avail - headBudget

    val head = StringBuilder()
    var hw = 0f
    var hIdx = 0
    while (hIdx < stem.length) {
        val cw = hermesCharDisplayWeight(stem[hIdx])
        if (hw + cw > headBudget) break
        head.append(stem[hIdx])
        hw += cw
        hIdx++
    }

    val tailChars = mutableListOf<Char>()
    var tw = 0f
    var tIdx = stem.length - 1
    while (tIdx >= hIdx) {
        val cw = hermesCharDisplayWeight(stem[tIdx])
        if (tw + cw > tailBudget) break
        tailChars.add(stem[tIdx])
        tw += cw
        tIdx--
    }
    tailChars.reverse()

    val safeHead = if (head.isNotEmpty()) head.toString() else stem.take(1)
    return "$safeHead…${tailChars.joinToString("")}$ext"
}

/**
 * 中间省略文件名文本组件：保留完整扩展名并在无障碍描述中保留完整原始文件名。
 */
@Composable
fun HermesMiddleEllipsisText(
    filename: String,
    modifier: Modifier = Modifier,
    maxDisplayWeight: Float = 26f,
    style: TextStyle = HermesDesign.textStyles.rowTitle,
    color: Color = HermesDesign.colors.onSurface,
) {
    val formatted =
        remember(filename, maxDisplayWeight) {
            formatHermesMiddleEllipsisFilename(filename, maxDisplayWeight)
        }
    Text(
        text = formatted,
        style = style,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.semantics { contentDescription = filename },
    )
}

private val HermesCommentLineRegex = Regex("^\\s*(//|#|\\*)")
private val HermesCodeTokenRegex =
    Regex(
        "(//.*$)|(\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*')|(@[A-Za-z_][A-Za-z0-9_]*)|\\b(package|import|class|data|enum|object|companion|fun|val|var|private|public|internal|override|suspend|return|if|else|when|for|while|in|is|true|false|null|const|let|function|async|await|try|catch)\\b|\\b(String|Int|Long|Boolean|List|Set|Map|Flow|Instant|ZoneId|DateTimeFormatter|Regex|Unit|Any)\\b|\\b(\\d+(?:\\.\\d+)?)\\b",
    )

/** 单趟正则语法高亮，避免多趟替换破坏嵌套 span，颜色取自 `HermesDesign.semanticColors.codeSyntax`。 */
fun highlightHermesCodeLine(
    line: String,
    syntax: HermesCodeSyntaxColors,
): AnnotatedString =
    buildAnnotatedString {
        if (HermesCommentLineRegex.containsMatchIn(line)) {
            pushStyle(SpanStyle(color = syntax.comment, fontStyle = FontStyle.Italic))
            append(line)
            pop()
            return@buildAnnotatedString
        }
        var last = 0
        for (match in HermesCodeTokenRegex.findAll(line)) {
            if (match.range.first > last) {
                append(line.substring(last, match.range.first))
            }
            val tokenText = match.value
            val style =
                when {
                    match.groups[1] != null -> SpanStyle(color = syntax.comment, fontStyle = FontStyle.Italic)
                    match.groups[2] != null -> SpanStyle(color = syntax.string)
                    match.groups[3] != null -> SpanStyle(color = syntax.annotation)
                    match.groups[4] != null -> SpanStyle(color = syntax.keyword, fontWeight = FontWeight.SemiBold)
                    match.groups[5] != null -> SpanStyle(color = syntax.type)
                    match.groups[6] != null -> SpanStyle(color = syntax.number)
                    else -> null
                }
            if (style != null) {
                pushStyle(style)
                append(tokenText)
                pop()
            } else {
                append(tokenText)
            }
            last = match.range.last + 1
        }
        if (last < line.length) {
            append(line.substring(last))
        }
    }

/**
 * 容器级横向滚动代码块：
 * - 仅代码块内部水平滚动，绝不撑宽外层消息流；
 * - 超过 [foldLineThreshold]（默认 18 行）默认折叠并显示底渐隐遮罩与「展开全部（共 N 行）」按钮；
 * - 集成等宽行号、单趟语法高亮与「复制 / 已复制」反馈。
 */
@Composable
fun HermesBoundedCodeBlock(
    code: String,
    language: String,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
    copied: Boolean = false,
    foldLineThreshold: Int = 18,
    foldedMaxHeight: Dp = 316.dp,
) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val syntax = semantic.codeSyntax
    val styles = HermesDesign.textStyles
    val dimens = HermesDesign.dimens
    val lines = remember(code) { code.split('\n') }
    val foldable = lines.size > foldLineThreshold
    var expanded by remember(code) { mutableStateOf(false) }
    val horizontalScrollState = rememberScrollState()
    val shape = RoundedCornerShape(dimens.radii.codeBlock)
    val highlightedLines =
        remember(lines, syntax) {
            lines.map { line -> highlightHermesCodeLine(line, syntax) }
        }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(syntax.container, shape)
                .border(1.dp, colors.outlineVariant, shape),
    ) {
        // 头部：语言标签 + 行数徽章 + 折叠/复制钮
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(syntax.headerContainer)
                    .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = language.ifBlank { "text" }.lowercase(),
                    style = styles.codeHeader,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier =
                        Modifier
                            .clip(CircleShape)
                            .background(syntax.container, CircleShape)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = "${lines.size} 行",
                        style = styles.badgeTabular,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (foldable) {
                    HermesCodeHeaderPill(
                        label = if (expanded) "收起" else "展开全部",
                        icon = if (expanded) HermesIcon.ChevronDown else HermesIcon.ChevronRight,
                        containerColor = colors.surface,
                        contentColor = colors.onSurface,
                        onClick = { expanded = !expanded },
                    )
                }
                HermesCodeHeaderPill(
                    label = if (copied) "已复制" else "复制",
                    icon = if (copied) HermesIcon.Check else HermesIcon.Copy,
                    containerColor = if (copied) semantic.successContainer else colors.surface,
                    contentColor = if (copied) semantic.onSuccessContainer else colors.onSurface,
                    onClick = { onCopy(code) },
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)

        // 代码主体：内部独立横向滚动 + 折叠底渐隐
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (foldable && !expanded) {
                            Modifier.heightIn(max = foldedMaxHeight).clipToBounds()
                        } else {
                            Modifier
                        },
                    ),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(horizontalScrollState)
                        .padding(top = 10.dp, bottom = 12.dp, end = 14.dp),
            ) {
                highlightedLines.forEachIndexed { idx, annotated ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = (idx + 1).toString(),
                            style = styles.codeLineNumber,
                            color = syntax.lineNumber,
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(36.dp).padding(end = 10.dp),
                        )
                        Text(
                            text = if (annotated.isEmpty()) AnnotatedString(" ") else annotated,
                            style = styles.codeBlock,
                            color = colors.onSurface,
                            softWrap = false,
                        )
                    }
                }
            }
            if (foldable && !expanded) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(52.dp)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, syntax.container),
                                ),
                            ),
                )
            }
        }

        if (foldable) {
            HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = dimens.sizes.minTouchTarget)
                        .background(colors.surfaceContainerLow)
                        .clickable(role = Role.Button, onClick = { expanded = !expanded }),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (expanded) "收起代码" else "展开全部（共 ${lines.size} 行）",
                    style = styles.buttonSmallLabel,
                    color = colors.primary,
                )
            }
        }
    }
}

@Composable
private fun HermesCodeHeaderPill(
    label: String,
    icon: HermesIcon,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .heightIn(min = 28.dp)
                .clip(CircleShape)
                .background(containerColor, CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 9.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HermesIconGlyph(
            icon = icon,
            contentDescription = null,
            size = HermesDesign.dimens.sizes.iconSmall,
            tint = contentColor,
        )
        Text(
            text = label,
            style = HermesDesign.textStyles.badgeTabular,
            color = contentColor,
            maxLines = 1,
        )
    }
}

private val HermesNumericCellRegex =
    Regex("^[$¥€+\\-]?\\d[\\d.,]*(\\s*(K|M|B|%|s|ms|MB|KB|GB|tok/s|/M|RPM))?$", RegexOption.IGNORE_CASE)

/**
 * 固定首列超宽表格容器（对齐 `.ex-table-shell`）：
 * - 第 1 列固定左侧（最大宽 `122dp`），横向滚动后右侧投射轻阴影提示层级；
 * - 右侧 `24dp` 边缘渐隐提示还有更多列，滚至末尾自动淡出；
 * - 零可见滚动条；数值列自动右对齐并启用 `tabular-nums`；尾列保留 `18dp` 右内边距。
 */
@Composable
fun HermesWideTableContainer(
    headers: List<String>,
    rows: List<List<String>>,
    modifier: Modifier = Modifier,
    stickyFirstColWidth: Dp = HermesDesign.dimens.sizes.stickyTableFirstColMax,
    columnWidth: Dp = 108.dp,
) {
    if (headers.isEmpty()) return
    val colors = HermesDesign.colors
    val styles = HermesDesign.textStyles
    val dimens = HermesDesign.dimens
    val peek = HermesPeekPolicy.Default
    val scrollState = rememberScrollState()
    val shape = RoundedCornerShape(dimens.radii.codeBlock)
    val isScrolledX = scrollState.value > 4
    val atScrollEnd = scrollState.maxValue <= 2 || scrollState.value >= scrollState.maxValue - 3
    val fadeAlpha by animateFloatAsState(
        targetValue = peek.wideTableTrailingFadeAlpha(atScrollEnd),
        animationSpec = HermesDesign.motion.tweenOrSnap(HermesMotionTokens.Durations.TableEdgeFadeMs),
        label = "hermesWideTableFade",
    )

    val numericColumns =
        remember(headers, rows) {
            headers.indices.map { colIdx ->
                if (colIdx == 0 || rows.isEmpty()) {
                    false
                } else {
                    val hits = rows.count { row -> HermesNumericCellRegex.matches(row.getOrNull(colIdx).orEmpty().trim()) }
                    hits >= ceil(rows.size * 0.6).toInt()
                }
            }
        }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(colors.surfaceContainerLow, shape)
                .border(1.dp, colors.outlineVariant, shape),
    ) {
        Row(modifier = Modifier.fillMaxWidth()) {
            // 固定首列（Sticky Column 1，右侧绘制 1dp 发丝边界）
            val dividerColor = colors.outlineVariant
            Column(
                modifier =
                    Modifier
                        .width(stickyFirstColWidth)
                        .zIndex(1f)
                        .then(
                            if (isScrolledX) {
                                Modifier.shadow(elevation = 4.dp, clip = false)
                            } else {
                                Modifier
                            },
                        ).background(colors.surfaceContainerLow)
                        .drawBehind {
                            val stroke = 1.dp.toPx()
                            drawLine(
                                color = dividerColor,
                                start = Offset(size.width - stroke / 2f, 0f),
                                end = Offset(size.width - stroke / 2f, size.height),
                                strokeWidth = stroke,
                            )
                        },
            ) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(colors.surfaceContainer)
                            .padding(horizontal = 11.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = headers.first(),
                        style = styles.tableHeader,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
                rows.forEachIndexed { rIdx, row ->
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 11.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = row.firstOrNull().orEmpty(),
                            style = styles.tableHeader,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (rIdx < rows.lastIndex) {
                        HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
                    }
                }
            }

            // 其余列独立横向滚动（零可见滚动条）
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .horizontalScroll(scrollState),
            ) {
                Row(
                    modifier =
                        Modifier
                            .background(colors.surfaceContainer)
                            .padding(end = peek.wideTableLastColumnExtraPadding),
                ) {
                    for (cIdx in 1 until headers.size) {
                        val isNum = numericColumns[cIdx]
                        Text(
                            text = headers[cIdx],
                            style = styles.tableHeader,
                            color = colors.onSurface,
                            textAlign = if (isNum) TextAlign.End else TextAlign.Start,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.width(columnWidth).padding(horizontal = 11.dp, vertical = 8.dp),
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
                rows.forEachIndexed { rIdx, row ->
                    Row(
                        modifier = Modifier.padding(end = peek.wideTableLastColumnExtraPadding),
                    ) {
                        for (cIdx in 1 until headers.size) {
                            val isNum = numericColumns[cIdx]
                            Text(
                                text = row.getOrNull(cIdx).orEmpty(),
                                style = if (isNum) styles.tableNumericCell else styles.tableCell,
                                color = colors.onSurface,
                                textAlign = if (isNum) TextAlign.End else TextAlign.Start,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.width(columnWidth).padding(horizontal = 11.dp, vertical = 8.dp),
                            )
                        }
                    }
                    if (rIdx < rows.lastIndex) {
                        HorizontalDivider(thickness = 1.dp, color = colors.outlineVariant)
                    }
                }
            }
        }

        // 右侧边缘渐隐提示（滚至最右自动隐去）
        if (fadeAlpha > 0.01f && headers.size > 2) {
            Box(
                modifier =
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = fadeAlpha },
            ) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.CenterEnd)
                            .width(peek.wideTableEdgeFadeWidth)
                            .fillMaxHeight()
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(Color.Transparent, colors.surfaceContainerLow),
                                ),
                            ),
                )
            }
        }
    }
}

// =============================================================================
// 5. 四层新用户引导：多孔 EvenOdd 聚光灯 & 双趟测量锚定提示卡
// =============================================================================

@Immutable
data class HermesSpotlightHole(
    val bounds: Rect,
    val cornerRadius: Dp = HermesMotionTokens.SpotlightMotion.CutoutCornerRadius,
)

enum class HermesCoachPlacement {
    Below,
    Above,
    Start,
    End,
}

@Immutable
data class HermesCoachMarkState(
    val badge: String,
    val title: String,
    val description: String,
    val stepIndex: Int? = null,
    val totalSteps: Int? = null,
    val skipLabel: String = "不再提示",
    val primaryLabel: String? = "知道了",
    val compact: Boolean = false,
    val placement: HermesCoachPlacement = HermesCoachPlacement.Below,
)

@Immutable
data class HermesCoachPlacementResult(
    val placement: HermesCoachPlacement,
    val cardTopPx: Float,
    val cardLeftPx: Float,
    val useCompact: Boolean,
)

/**
 * 双趟测量放置算法（对齐 `docs/design-system/02-components-and-states.md` 与横屏防重叠逻辑）：
 * - 以 `12dp` 净空优先放置于主光环下方，空间不足自动翻转至上方；
 * - 上下均不足时启用 `compact` 紧凑态；
 * - 横屏模式下若垂直方向重叠且左右空间充足，自动切至光环侧方。
 */
fun resolveHermesCoachCardPlacement(
    primaryRing: Rect,
    cardWidthPx: Float,
    cardHeightPx: Float,
    hostWidthPx: Float,
    safeTopPx: Float,
    safeBottomPx: Float,
    clearancePx: Float,
    horizontalMarginPx: Float,
    isLandscape: Boolean,
): HermesCoachPlacementResult {
    val spaceBelow = safeBottomPx - (primaryRing.bottom + clearancePx)
    val spaceAbove = (primaryRing.top - clearancePx) - safeTopPx
    val useCompact = max(spaceBelow, spaceAbove) < cardHeightPx

    if (isLandscape && max(spaceBelow, spaceAbove) < cardHeightPx) {
        val roomRight = (hostWidthPx - horizontalMarginPx) - (primaryRing.right + clearancePx)
        val roomLeft = (primaryRing.left - clearancePx) - horizontalMarginPx
        if (roomRight >= cardWidthPx) {
            val maxTop = max(safeTopPx, safeBottomPx - cardHeightPx)
            val top = (primaryRing.top + (primaryRing.height - cardHeightPx) / 2f).coerceIn(safeTopPx, maxTop)
            return HermesCoachPlacementResult(HermesCoachPlacement.End, top, primaryRing.right + clearancePx, useCompact)
        }
        if (roomLeft >= cardWidthPx) {
            val maxTop = max(safeTopPx, safeBottomPx - cardHeightPx)
            val top = (primaryRing.top + (primaryRing.height - cardHeightPx) / 2f).coerceIn(safeTopPx, maxTop)
            return HermesCoachPlacementResult(HermesCoachPlacement.Start, top, primaryRing.left - clearancePx - cardWidthPx, useCompact)
        }
    }

    val placeBelow = spaceBelow >= cardHeightPx || (spaceBelow >= spaceAbove && spaceBelow >= 90f)
    val rawTop =
        if (placeBelow) {
            if (spaceBelow >= cardHeightPx) primaryRing.bottom + clearancePx else max(primaryRing.bottom + 10f, safeBottomPx - cardHeightPx)
        } else {
            max(safeTopPx, primaryRing.top - clearancePx - cardHeightPx)
        }
    val clampedTop = rawTop.coerceIn(safeTopPx, max(safeTopPx, safeBottomPx - cardHeightPx))
    val targetCx = primaryRing.left + primaryRing.width / 2f
    val maxLeft = max(horizontalMarginPx, hostWidthPx - cardWidthPx - horizontalMarginPx)
    val clampedLeft = (targetCx - cardWidthPx / 2f).coerceIn(horizontalMarginPx, maxLeft)
    return HermesCoachPlacementResult(
        placement = if (placeBelow) HermesCoachPlacement.Below else HermesCoachPlacement.Above,
        cardTopPx = clampedTop,
        cardLeftPx = clampedLeft,
        useCompact = useCompact,
    )
}

/**
 * 多孔 `PathFillType.EvenOdd` 聚光灯遮罩与主目标脉冲光环（支持同时挖空主目标 + 输入栏 + IME）。
 */
@Composable
fun HermesSpotlightOverlay(
    primaryHole: HermesSpotlightHole,
    modifier: Modifier = Modifier,
    extraHoles: List<HermesSpotlightHole> = emptyList(),
    dimBackdrop: Boolean = true,
) {
    val semantic = HermesDesign.semanticColors
    val reducedMotion = rememberHermesReducedMotion()
    val spotlightMotion = HermesDesign.motion.spotlight

    val pulseProgress: Float =
        if (reducedMotion) {
            0f
        } else {
            val transition = rememberInfiniteTransition(label = "hermesSpotlightPulse")
            val animated by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = spotlightMotion.infinitePulseSpec(),
                label = "hermesSpotlightPulseProgress",
            )
            animated
        }

    Canvas(modifier = modifier.fillMaxSize()) {
        if (dimBackdrop) {
            val path =
                Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(Rect(Offset.Zero, size))
                    val allHoles =
                        buildList {
                            add(primaryHole)
                            addAll(extraHoles)
                        }
                    allHoles.forEach { hole ->
                        val r = hole.cornerRadius.toPx().coerceAtMost(min(hole.bounds.width, hole.bounds.height) / 2f)
                        addRoundRect(RoundRect(rect = hole.bounds, cornerRadius = CornerRadius(r, r)))
                    }
                }
            drawPath(path = path, color = semantic.spotlightScrim)
        }

        // 外圈呼吸光晕（3dp -> 7dp）与主 2dp 高亮环
        val haloSpreadPx =
            spotlightMotion.HaloMinSpread.toPx() +
                (spotlightMotion.HaloMaxSpread.toPx() - spotlightMotion.HaloMinSpread.toPx()) * pulseProgress
        val haloAlpha =
            spotlightMotion.HaloMaxAlpha -
                (spotlightMotion.HaloMaxAlpha - spotlightMotion.HaloMinAlpha) * pulseProgress
        val ringCornerPx = spotlightMotion.RingCornerRadius.toPx()
        val haloRect = primaryHole.bounds.inflate(haloSpreadPx)
        drawRoundRect(
            color = semantic.spotlightRing.copy(alpha = haloAlpha),
            topLeft = haloRect.topLeft,
            size = Size(haloRect.width, haloRect.height),
            cornerRadius = CornerRadius(ringCornerPx + haloSpreadPx * 0.5f),
            style = Stroke(width = haloSpreadPx),
        )
        drawRoundRect(
            color = semantic.spotlightRing,
            topLeft = primaryHole.bounds.topLeft,
            size = Size(primaryHole.bounds.width, primaryHole.bounds.height),
            cornerRadius = CornerRadius(ringCornerPx),
            style = Stroke(width = spotlightMotion.RingStrokeWidth.toPx()),
        )
    }
}

/**
 * 不透明高对比锚定提示卡（浅色 `surfaceContainerLowest` / 深色 `surfaceContainerHigh`，12dp 净空）。
 */
@Composable
fun HermesCoachMarkCard(
    state: HermesCoachMarkState,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
    onPrimaryClick: (() -> Unit)? = null,
) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val styles = HermesDesign.textStyles
    val dimens = HermesDesign.dimens
    val shape = RoundedCornerShape(dimens.radii.card)

    Surface(
        modifier =
            modifier
                .widthIn(max = dimens.sizes.coachCardWidth)
                .shadow(elevation = dimens.elevation.coachCard, shape = shape, clip = false)
                .border(1.dp, semantic.coachCardBorder, shape),
        shape = shape,
        color = semantic.coachCardContainer,
        contentColor = semantic.onCoachCard,
    ) {
        Column(
            modifier =
                Modifier.padding(
                    horizontal = if (state.compact) 13.dp else 15.dp,
                    vertical = if (state.compact) 9.dp else 12.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(if (state.compact) 5.dp else 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesIconGlyph(
                        icon = HermesIcon.Spark,
                        contentDescription = null,
                        size = 13.dp,
                        tint = colors.primary,
                    )
                    Text(
                        text = state.badge,
                        style = styles.badgeTabular,
                        color = colors.primary,
                    )
                }
                Box(
                    modifier =
                        Modifier
                            .defaultMinSize(
                                minWidth = dimens.sizes.minTouchTarget,
                                minHeight = dimens.sizes.minTouchTarget,
                            ).clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onSkip),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = state.skipLabel,
                        style = styles.chipLabel.copy(fontWeight = FontWeight.Medium),
                        color = semantic.onCoachCardSecondary,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = state.title,
                style = if (state.compact) styles.bannerTitle.copy(fontWeight = FontWeight.Bold) else styles.coachTitle,
                color = semantic.onCoachCard,
            )

            Text(
                text = state.description,
                style = if (state.compact) styles.bannerBody else styles.coachBody,
                color = semantic.onCoachCardSecondary,
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.stepIndex != null && state.totalSteps != null && state.totalSteps > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        for (idx in 0 until state.totalSteps) {
                            val isCurrent = idx == state.stepIndex
                            val isDone = idx < state.stepIndex
                            val dotWidth by animateDpAsState(
                                targetValue =
                                    if (isCurrent) {
                                        HermesMotionTokens.SpotlightMotion.DotActiveWidth
                                    } else {
                                        HermesMotionTokens.SpotlightMotion.DotInactiveWidth
                                    },
                                animationSpec = HermesDesign.motion.tweenOrSnap(HermesMotionTokens.SpotlightMotion.DotMorphDurationMs),
                                label = "hermesCoachDot",
                            )
                            val dotColor =
                                when {
                                    isCurrent -> colors.primary
                                    isDone -> colors.primary.copy(alpha = 0.45f)
                                    else -> colors.outlineVariant
                                }
                            Box(
                                modifier =
                                    Modifier
                                        .size(width = dotWidth, height = 6.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                if (!state.primaryLabel.isNullOrBlank() && onPrimaryClick != null) {
                    Box(
                        modifier =
                            Modifier
                                .defaultMinSize(
                                    minWidth = dimens.sizes.minTouchTarget,
                                    minHeight = dimens.sizes.minTouchTarget,
                                ).clickable(role = Role.Button, onClick = onPrimaryClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .heightIn(min = 32.dp)
                                    .clip(CircleShape)
                                    .background(colors.primary, CircleShape)
                                    .padding(horizontal = 13.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = state.primaryLabel,
                                style = styles.chipLabel,
                                color = colors.onPrimary,
                            )
                        }
                    }
                }
            }
        }
    }
}

// =============================================================================
// 6. 悬浮气泡状态与动态 2/3 视口边界规格（零头像、零名称、零常驻 ×）
// =============================================================================

/** 悬浮气泡 10 态状态机（对齐 `docs/design-system/02-components-and-states.md` 与 `SessionBubble.kt`）。 */
enum class HermesBubbleState {
    Standby,
    Thinking,
    Working,
    Streaming,
    Reading,
    Actions,
    Keyboard,
    Approval,
    Clarify,
    Dismissed,
}

/**
 * 悬浮气泡几何与定时规格单一事实源：
 * - 最大宽高严格受限为实时宿主视口 `2/3 × 2/3`，水平边缘保留 `10dp` 边距；
 * - 贴边待机态为 `18dp × 56dp` 细手柄；
 * - 被动气泡正文严格禁止展示 Bot 头像、Bot 名称、`· 这台手机`（D-01 已拍板）、`已完成 N 步`、常驻 `×` 与发送成功 Toast；
 * - 生产混合原生安全边界（D-03 已拍板）：审批/澄清与键盘/语音显式发送经提示胶囊切入前台 `SessionReplyActivity`（`FLAG_SECURE`，满足 `R26`）；
 * - 串联审批/澄清队列在拒绝 `1/2` 时立即取消后续关联请求。
 */
@Immutable
data class HermesBubbleBoundsSpec(
    val gestureConfig: HermesBubbleGestureConfig = HermesBubbleGestureConfig(),
    val cornerRadius: Dp = 24.dp,
    val standbyCornerRadius: Dp = 14.dp,
    val actionsFooterHeight: Dp = 60.dp,
    val bodyOnlyFooterReserve: Dp = 12.dp,
    val keyboardBodyMaxHeight: Dp = 210.dp,
    val forbidAvatarAndName: Boolean = true,
    val forbidDeviceSuffix: Boolean = true,
    val forbidStepSummaryPrefix: Boolean = true,
    val forbidSuccessToast: Boolean = true,
    val denyApprovalCancelsRemainingQueue: Boolean = true,
) {
    /** 单调宽度曲线（对齐 `docs/design-system/03-motion-gestures-responsive.md`），严禁超出实时 `2/3` 视口上限。 */
    fun targetWidth(
        state: HermesBubbleState,
        hostWidth: Dp,
        textLength: Int = 0,
        actionNameLength: Int = 0,
    ): Dp {
        val rawMaxW = floor(hostWidth.value * gestureConfig.maxViewportWidthFraction).dp
        val maxW = minOf(gestureConfig.maxExpandedWidthCap, maxOf(gestureConfig.minExpandedWidth, rawMaxW))
        return when (state) {
            HermesBubbleState.Standby -> gestureConfig.standbyHandleWidth
            HermesBubbleState.Thinking -> minOf(68.dp, maxW)
            HermesBubbleState.Working -> {
                val est = (actionNameLength.coerceAtLeast(3) * 15 + 44).dp
                est.coerceIn(128.dp, minOf(232.dp, maxW))
            }
            HermesBubbleState.Approval,
            HermesBubbleState.Clarify,
            -> minOf(246.dp, maxW)
            HermesBubbleState.Actions,
            HermesBubbleState.Keyboard,
            -> {
                val floorW = minOf(226.dp, maxW)
                val growW = minOf(maxW, (168 + min(81, textLength * 2)).dp)
                maxOf(floorW, growW)
            }
            HermesBubbleState.Streaming,
            HermesBubbleState.Reading,
            -> (44 + textLength * 13).dp.coerceIn(108.dp, maxW)
            HermesBubbleState.Dismissed -> 0.dp
        }
    }

    /** 计算给定实时宿主宽高与气泡状态下的合法边界和正文区最大高度。 */
    fun resolveBounds(
        state: HermesBubbleState,
        hostWidth: Dp,
        hostHeight: Dp,
        bubbleHeight: Dp,
        textLength: Int = 0,
        actionNameLength: Int = 0,
    ): HermesBubbleBounds {
        val isStandby = state == HermesBubbleState.Standby
        val width = targetWidth(state, hostWidth, textLength, actionNameLength)
        val footerReserve =
            if (state == HermesBubbleState.Actions || state == HermesBubbleState.Keyboard) {
                actionsFooterHeight
            } else {
                bodyOnlyFooterReserve
            }
        val base =
            gestureConfig.computeBounds(
                hostWidth = hostWidth,
                hostHeight = hostHeight,
                bubbleWidth = width,
                bubbleHeight = bubbleHeight,
                footerHeight = footerReserve,
                isStandby = isStandby,
            )
        return if (state == HermesBubbleState.Keyboard) {
            base.copy(bodyMaxHeight = minOf(base.bodyMaxHeight, keyboardBodyMaxHeight))
        } else {
            base
        }
    }

    /** 计算停靠侧的水平起点 `x`（待机态贴边 `0dp`，展开态保留 `10dp` 边距）。 */
    fun dockedLeft(
        state: HermesBubbleState,
        side: HermesBubbleDockSide,
        hostWidth: Dp,
        bubbleWidth: Dp,
    ): Dp {
        if (state == HermesBubbleState.Standby) {
            return if (side == HermesBubbleDockSide.Right) {
                (hostWidth - gestureConfig.standbyHandleWidth).coerceAtLeast(0.dp)
            } else {
                0.dp
            }
        }
        val margin = gestureConfig.horizontalEdgeMargin
        return if (side == HermesBubbleDockSide.Right) {
            (hostWidth - bubbleWidth - margin).coerceAtLeast(margin)
        } else {
            margin
        }
    }

    /** 委托 `HermesMotionTokens.BubbleTimers` 解析 `5s / 10s / 18s` 自适应待机时长。 */
    fun standbyDurationMillis(
        state: HermesBubbleState,
        textLength: Int,
    ): Long =
        when (state) {
            HermesBubbleState.Actions -> HermesMotionTokens.BubbleTimers.ActionsStandbyMs
            HermesBubbleState.Reading -> HermesMotionTokens.BubbleTimers.adaptiveStandbyMillis(textLength)
            else -> 0L
        }

    /** 委托 `HermesMotionTokens.BubbleTimers` 判断是否进入贴边前 `1.5s` 变暗预警。 */
    fun isDimmingWarning(
        state: HermesBubbleState,
        hasBodyText: Boolean,
        remainingMillis: Long,
    ): Boolean {
        val willTuck = state == HermesBubbleState.Reading || (state == HermesBubbleState.Actions && !hasBodyText)
        return HermesMotionTokens.BubbleTimers.shouldDimBeforeStandby(remainingMillis, willTuck)
    }

    /** 正文滚动时顺延 `+10s`（上限 `30s`）。 */
    fun extendOnBodyScroll(
        state: HermesBubbleState,
        currentRemainingMillis: Long,
    ): Long =
        HermesMotionTokens.BubbleTimers.extendedStandbyMillis(
            currentRemainingMs = currentRemainingMillis,
            inActionsState = state == HermesBubbleState.Actions,
        )

    companion object {
        val Default = HermesBubbleBoundsSpec()
    }
}
