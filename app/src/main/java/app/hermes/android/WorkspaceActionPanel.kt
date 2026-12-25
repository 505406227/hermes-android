package app.hermes.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.ensureMinimumContrast
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.rememberHermesReducedMotion

internal fun workspaceActionPanelTitle(tab: HomeTab): String = if (tab == HomeTab.Activity) "计划与协作" else "文件与工具"

internal fun workspaceActionPanelSummary(
    tab: HomeTab,
    deliveries: Int,
): String =
    if (tab == HomeTab.Activity) {
        if (deliveries > 0) "$deliveries 条未读投递 · 定时任务、项目与看板" else "定时任务、项目与看板"
    } else {
        "工作区文件、网页与开发"
    }

internal data class WorkspaceActionSpec(
    val key: String,
    val title: String,
    val icon: HermesIcon,
    val description: String? = null,
    val badge: String? = null,
    val tag: String? = null,
    val expanded: Boolean? = null,
    val indented: Boolean = false,
    val onClick: () -> Unit,
)

/** Single source of truth for Activity ("计划与协作") and Resources ("文件与工具") grouped actions. */
internal fun LazyListScope.workspaceActionGroups(
    tab: HomeTab,
    bots: List<SidebarBotFilterOption>,
    deliveries: Int,
    pickingBot: Boolean,
    onTogglePickingBot: () -> Unit,
    onOpenSchedule: (String) -> Unit,
    onOpenModule: (ParityRoute) -> Unit,
    onOpenProjects: () -> Unit,
    onOpenBrowser: () -> Unit,
) {
    if (tab == HomeTab.Activity) {
        val scheduleRows =
            buildList {
                add(
                    WorkspaceActionSpec(
                        key = "action-schedule",
                        title = "定时任务",
                        icon = HermesIcon.Calendar,
                        description = if (bots.isEmpty()) "先选择可用的伙伴" else null,
                        tag = "activity-schedule",
                        expanded = if (bots.size == 1) null else pickingBot,
                        onClick = {
                            val only = bots.singleOrNull()
                            if (only == null) onTogglePickingBot() else onOpenSchedule(only.profile)
                        },
                    ),
                )
                if (pickingBot) {
                    if (bots.isEmpty()) {
                        add(
                            WorkspaceActionSpec(
                                key = "action-gateway",
                                title = "管理连接",
                                icon = HermesIcon.Server,
                                tag = "activity-gateway",
                                indented = true,
                                onClick = { onOpenModule(ParityRoute.GatewayConnections) },
                            ),
                        )
                    } else {
                        bots.forEachIndexed { index, bot ->
                            add(
                                WorkspaceActionSpec(
                                    key = "action-bot:$index:${bot.profile}",
                                    title = bot.label,
                                    icon = HermesIcon.Bot,
                                    description = bot.profile.takeIf { it != bot.label },
                                    tag = "activity-schedule-bot-${bot.profile}",
                                    indented = true,
                                    onClick = { onOpenSchedule(bot.profile) },
                                ),
                            )
                        }
                    }
                }
                add(
                    WorkspaceActionSpec(
                        key = "action-routines",
                        title = "投递记录",
                        icon = HermesIcon.Inbox,
                        description = if (deliveries > 0) "$deliveries 条未读" else "定时运行的回复",
                        badge = deliveries.takeIf { it > 0 }?.toString(),
                        tag = "activity-routines",
                        onClick = { onOpenModule(ParityRoute.RoutinesInbox) },
                    ),
                )
                add(
                    WorkspaceActionSpec(
                        key = "action-templates",
                        title = "任务模板",
                        icon = HermesIcon.Prompt,
                        tag = "activity-templates",
                        onClick = { onOpenModule(ParityRoute.TaskTemplates) },
                    ),
                )
            }
        val collaborationRows =
            listOf(
                WorkspaceActionSpec(
                    key = "action-projects",
                    title = "项目",
                    icon = HermesIcon.Workgroup,
                    tag = "activity-projects",
                    onClick = onOpenProjects,
                ),
                WorkspaceActionSpec(
                    key = "action-kanban",
                    title = "看板",
                    icon = HermesIcon.Columns,
                    tag = "activity-kanban",
                    onClick = { onOpenModule(ParityRoute.Kanban) },
                ),
                WorkspaceActionSpec(
                    key = "action-command-center",
                    title = "指挥中心",
                    icon = HermesIcon.PanelsVertical,
                    tag = "activity-command-center",
                    onClick = { onOpenModule(ParityRoute.CommandCenter) },
                ),
            )
        workspaceActionSection("计划与投递", scheduleRows)
        workspaceActionSection("项目与协作", collaborationRows)
    } else {
        val fileRows =
            listOf(
                WorkspaceActionSpec(
                    key = "action-files",
                    title = "工作区文件",
                    icon = HermesIcon.Folder,
                    tag = "resources-files",
                    onClick = { onOpenModule(ParityRoute.WorkspaceFiles()) },
                ),
                WorkspaceActionSpec(
                    key = "action-browser",
                    title = "浏览网页",
                    icon = HermesIcon.Browser,
                    tag = "resources-browser",
                    onClick = onOpenBrowser,
                ),
                WorkspaceActionSpec(
                    key = "action-import",
                    title = "导入外部会话",
                    icon = HermesIcon.Download,
                    tag = "resources-import",
                    onClick = { onOpenModule(ParityRoute.ForeignSessionImport) },
                ),
            )
        val devRows =
            listOf(
                WorkspaceActionSpec(
                    key = "action-git",
                    title = "Git 审查与工作树",
                    icon = HermesIcon.Branch,
                    tag = "resources-git",
                    onClick = { onOpenModule(ParityRoute.GitReview) },
                ),
                WorkspaceActionSpec(
                    key = "action-terminal",
                    title = "终端",
                    icon = HermesIcon.Terminal,
                    tag = "resources-terminal",
                    onClick = { onOpenModule(ParityRoute.Terminal) },
                ),
                WorkspaceActionSpec(
                    key = "action-bot-screen",
                    title = "Bot 桌面",
                    icon = HermesIcon.Fullscreen,
                    tag = "resources-bot-screen",
                    onClick = { onOpenModule(ParityRoute.BotScreen) },
                ),
            )
        workspaceActionSection("文件与网页", fileRows)
        workspaceActionSection("开发", devRows)
    }
}

private fun LazyListScope.workspaceActionSection(
    title: String,
    rows: List<WorkspaceActionSpec>,
) {
    item(key = "section:$title") {
        DirectoryTitle(title)
    }
    itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
        val shape = HermesDesign.dimens.radii.segmentedRowShape(index, rows.size)
        WorkspaceActionRow(
            spec = row,
            shape = shape,
            modifier = Modifier.padding(bottom = if (index < rows.lastIndex) HermesDesign.dimens.spacing.segmentedGroupGap else 0.dp),
        )
    }
}

@Composable
private fun WorkspaceActionRow(
    spec: WorkspaceActionSpec,
    shape: Shape,
    modifier: Modifier = Modifier,
) {
    val colors = HermesDesign.colors
    val background = if (spec.indented) colors.surfaceContainer else colors.surfaceContainerLow
    val accent = ensureMinimumContrast(colors.primary, background)
    val ink = colors.onSurface
    val secondary = ensureMinimumContrast(colors.onSurfaceVariant, background)
    val iconWell = colors.primaryContainer.copy(alpha = if (spec.indented) 0.55f else 0.72f)
    val iconInk = ensureMinimumContrast(colors.onPrimaryContainer, iconWell)
    val trailingChevron =
        if (spec.expanded != null) {
            Modifier.hermesChevron(open = spec.expanded, closedDegrees = 0f, openDegrees = 90f)
        } else {
            Modifier
        }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = HermesDesign.dimens.sizes.minTouchTarget)
            .clip(shape)
            .background(background, shape)
            .then(if (spec.tag == null) Modifier else Modifier.testTag(spec.tag))
            .semantics {
                if (spec.expanded != null) {
                    stateDescription = if (spec.expanded) "已展开" else "已收起"
                }
            }.clickable(role = Role.Button, onClick = spec.onClick)
            .padding(
                start = if (spec.indented) 22.dp else 14.dp,
                end = 14.dp,
                top = 11.dp,
                bottom = 11.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(if (spec.indented) 30.dp else 34.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(iconWell),
            contentAlignment = Alignment.Center,
        ) {
            HermesIconGlyph(spec.icon, null, size = if (spec.indented) 16.dp else 18.dp, tint = iconInk)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = spec.title,
                color = ink,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!spec.description.isNullOrBlank()) {
                Text(
                    text = spec.description,
                    color = secondary,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!spec.badge.isNullOrBlank()) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(colors.primaryContainer)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = spec.badge,
                    color = ensureMinimumContrast(colors.onPrimaryContainer, colors.primaryContainer),
                    style = HermesDesign.textStyles.badgeTabular,
                    maxLines = 1,
                )
            }
        }
        HermesIconGlyph(
            icon = HermesIcon.ChevronRight,
            contentDescription = null,
            size = 15.dp,
            tint = if (spec.expanded == true) accent else secondary,
            modifier = trailingChevron,
        )
    }
}

/** Single compact Aqua dock at the bottom of narrow workspaces so management tools never split the feed. */
@Composable
internal fun WorkspaceActionTriggerBar(
    tab: HomeTab,
    deliveries: Int,
    open: Boolean,
    compact: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = HermesDesign.colors
    val title = workspaceActionPanelTitle(tab)
    val summary = workspaceActionPanelSummary(tab, deliveries)
    val icon = if (tab == HomeTab.Activity) HermesIcon.PanelsVertical else HermesIcon.Tool
    val shape = RoundedCornerShape(20.dp)
    val horizontalPad = if (compact) 12.dp else 16.dp
    val verticalPad = if (compact) 6.dp else 10.dp
    Box(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = horizontalPad, vertical = verticalPad),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .heightIn(min = HermesDesign.dimens.sizes.minTouchTarget)
                .matteTonalSurface(
                    shape = shape,
                    containerColor = colors.surfaceContainerHigh,
                    elevation = 3.dp,
                ).clip(shape)
                .focusRequester(focusRequester)
                .testTag("workspace-action-trigger")
                .semantics {
                    role = Role.Button
                    stateDescription = if (open) "已展开" else "已收起"
                }.clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = if (compact) 8.dp else 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(if (compact) 30.dp else 34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                HermesIconGlyph(
                    icon = icon,
                    contentDescription = null,
                    size = if (compact) 16.dp else 18.dp,
                    tint = ensureMinimumContrast(colors.onPrimaryContainer, colors.primaryContainer),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    color = colors.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = if (compact) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!compact) {
                    Text(
                        text = summary,
                        color = ensureMinimumContrast(colors.onSurfaceVariant, colors.surfaceContainerHigh),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (tab == HomeTab.Activity && deliveries > 0) {
                Box(
                    Modifier
                        .clip(CircleShape)
                        .background(colors.primaryContainer)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = deliveries.toString(),
                        color = ensureMinimumContrast(colors.onPrimaryContainer, colors.primaryContainer),
                        style = HermesDesign.textStyles.badgeTabular,
                        maxLines = 1,
                    )
                }
            }
            HermesIconGlyph(
                icon = HermesIcon.ChevronDown,
                contentDescription = null,
                size = 16.dp,
                tint = ensureMinimumContrast(colors.primary, colors.surfaceContainerHigh),
                modifier = Modifier.hermesChevron(open = open, closedDegrees = 180f, openDegrees = 0f),
            )
        }
    }
}

/** In-window scrollable Aqua sheet for narrow viewports; handles short heights, 2x font, swipe, close button, back and Escape. */
@Composable
internal fun WorkspaceActionSheetOverlay(
    open: Boolean,
    tab: HomeTab,
    maxHeight: Dp,
    compact: Boolean,
    listState: LazyListState,
    onDismiss: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    val colors = HermesDesign.colors
    val reducedMotion = rememberHermesReducedMotion()
    val panelTitle = workspaceActionPanelTitle(tab)
    val closeFocus = remember { FocusRequester() }
    var dragOffsetPx by remember(open) { mutableFloatStateOf(0f) }
    val dismissThresholdPx = with(LocalDensity.current) { 56.dp.toPx() }
    val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val sheetMaxHeight = (maxHeight * if (compact) 0.92f else 0.84f).coerceAtLeast(156.dp)

    AnimatedVisibility(
        visible = open,
        enter = if (reducedMotion) EnterTransition.None else fadeIn(animationSpec = HermesMotionTokens.effectsFastSpec()),
        exit = if (reducedMotion) ExitTransition.None else fadeOut(animationSpec = HermesMotionTokens.effectsFastSpec()),
        modifier = Modifier.fillMaxSize(),
    ) {
        LaunchedEffect(Unit) {
            listState.scrollToItem(0)
            runCatching { closeFocus.requestFocus() }
        }
        Box(
            Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onDismiss()
                        true
                    } else {
                        false
                    }
                },
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.34f))
                    .semantics {
                        contentDescription = "关闭$panelTitle"
                        role = Role.Button
                    }.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
            val visualOffset = if (reducedMotion) 0f else dragOffsetPx.coerceAtMost(dismissThresholdPx * 2f)
            Surface(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .animateEnterExit(
                            enter = slideInVertically(animationSpec = HermesMotionTokens.spatialFastSpec<IntOffset>()) { it / 3 },
                            exit = slideOutVertically(animationSpec = HermesMotionTokens.spatialFastSpec<IntOffset>()) { it / 3 },
                        ).fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .heightIn(max = sheetMaxHeight)
                        .graphicsLayer { translationY = visualOffset }
                        .border(1.dp, colors.outlineVariant.copy(alpha = 0.65f), sheetShape)
                        .testTag("workspace-action-panel")
                        .semantics { paneTitle = panelTitle }
                        .focusGroup(),
                shape = sheetShape,
                color = colors.surfaceContainer,
                tonalElevation = 3.dp,
                shadowElevation = 12.dp,
            ) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .pointerInput(onDismiss) {
                                detectVerticalDragGestures(
                                    onDragEnd = {
                                        if (dragOffsetPx >= dismissThresholdPx) onDismiss()
                                        dragOffsetPx = 0f
                                    },
                                    onDragCancel = { dragOffsetPx = 0f },
                                    onVerticalDrag = { _, dragAmount ->
                                        dragOffsetPx = (dragOffsetPx + dragAmount).coerceAtLeast(0f)
                                    },
                                )
                            },
                    ) {
                        if (maxHeight >= 320.dp) {
                            Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                                HermesBottomSheetHandle()
                            }
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = 18.dp,
                                    end = 6.dp,
                                    top = if (maxHeight < 320.dp) 4.dp else 0.dp,
                                    bottom = 4.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = panelTitle,
                                color = colors.onSurface,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).semantics { heading() },
                            )
                            HermesIconTouchButton(
                                icon = HermesIcon.Close,
                                contentDescription = "关闭$panelTitle",
                                onClick = onDismiss,
                                modifier =
                                    Modifier
                                        .focusRequester(closeFocus)
                                        .focusProperties { canFocus = true }
                                        .focusable()
                                        .onPreviewKeyEvent { event ->
                                            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                                                onDismiss()
                                                true
                                            } else {
                                                false
                                            }
                                        }.testTag("workspace-action-close"),
                            )
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("workspace-action-list"),
                        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 18.dp),
                        content = content,
                    )
                }
            }
        }
    }
}

/** Dedicated auxiliary action column for wide workspaces (medium / expanded windows). */
@Composable
internal fun WorkspaceActionColumn(
    tab: HomeTab,
    maxWidth: Dp,
    inlineHeader: Boolean,
    listState: LazyListState,
    content: LazyListScope.() -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = HermesDesign.colors
    val largeFont = LocalDensity.current.fontScale > 1.5f
    val columnWidth = (maxWidth * 0.37f).coerceIn(if (largeFont) 276.dp else 256.dp, if (largeFont) 412.dp else 368.dp)
    val panelTitle = workspaceActionPanelTitle(tab)
    Column(
        modifier
            .width(columnWidth)
            .fillMaxHeight()
            .background(if (colors.surface.luminance() < 0.5f) colors.surface else colors.surfaceContainerLowest)
            .then(if (inlineHeader) Modifier.statusBarsPadding() else Modifier)
            .semantics { paneTitle = panelTitle }
            .focusGroup(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("directory-tools"),
            contentPadding = PaddingValues(start = 14.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
        ) {
            item(key = "column-heading") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 8.dp)
                        .semantics(mergeDescendants = true) { heading() },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesIconGlyph(
                        icon = if (tab == HomeTab.Activity) HermesIcon.PanelsVertical else HermesIcon.Tool,
                        contentDescription = null,
                        size = 18.dp,
                        tint = colors.primary,
                    )
                    Text(
                        text = panelTitle,
                        color = colors.onSurface,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            content()
        }
    }
}
