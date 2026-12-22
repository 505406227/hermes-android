package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal sealed interface CommandPaletteDispatchResult {
    data class Executed(
        val item: CommandPaletteItem,
    ) : CommandPaletteDispatchResult

    data class NeedsConfirmation(
        val item: CommandPaletteItem,
        val message: String,
    ) : CommandPaletteDispatchResult

    data class BlockedUnavailable(
        val item: CommandPaletteItem,
        val reason: String,
    ) : CommandPaletteDispatchResult
}

/**
 * Stateful controller for Section G Global Search & Command Palette.
 * Ready for direct wiring into `MainActivity.kt` / `ChatScreen.kt` (pull-down, search icon,
 * long-press shortcut, or external keyboard Ctrl/Cmd+K).
 */
internal class CommandPaletteController(
    private val usageTracker: CommandPaletteUsageTracker,
    private val engine: CommandPaletteSearchEngine = CommandPaletteSearchEngine(usageTracker),
    private val onDispatchTarget: (CommandPaletteTarget, CommandPaletteItem) -> Unit,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    var visible by mutableStateOf(false)
        private set

    var query by mutableStateOf("")
        private set

    var selectedCategory by mutableStateOf<CommandPaletteCategory?>(null)
        private set

    var pendingConfirmation by mutableStateOf<CommandPaletteItem?>(null)
        private set

    var blockedNotice by mutableStateOf<String?>(null)
        private set

    var revision by mutableIntStateOf(0)
        private set

    private var currentSnapshot by mutableStateOf(CommandPaletteDataSourceSnapshot())
    private var indexedItems by mutableStateOf<List<CommandPaletteItem>>(emptyList())

    fun updateSnapshot(snapshot: CommandPaletteDataSourceSnapshot) {
        val scopeChanged = currentSnapshot.scope.storageKey != snapshot.scope.storageKey
        currentSnapshot = snapshot
        indexedItems = CommandPaletteIndexBuilder.buildItems(snapshot)
        if (scopeChanged) {
            pendingConfirmation = null
            blockedNotice = null
        } else {
            val pending = pendingConfirmation
            if (pending != null) {
                val refreshed = indexedItems.firstOrNull { it.id == pending.id }
                if (refreshed == null || !refreshed.isAvailable) {
                    pendingConfirmation = null
                } else {
                    pendingConfirmation = refreshed
                }
            }
        }
        revision++
    }

    fun open(
        initialQuery: String = "",
        initialCategory: CommandPaletteCategory? = null,
    ) {
        query = initialQuery
        selectedCategory = initialCategory
        pendingConfirmation = null
        blockedNotice = null
        visible = true
    }

    fun close() {
        visible = false
        pendingConfirmation = null
        blockedNotice = null
    }

    fun onQueryChange(next: String) {
        query = next
        blockedNotice = null
    }

    fun selectCategory(category: CommandPaletteCategory?) {
        selectedCategory = category
        blockedNotice = null
    }

    fun currentHits(limit: Int = 80): List<CommandPaletteSearchHit> =
        engine.search(
            items = indexedItems,
            query = query,
            scopeKey = currentSnapshot.scope.storageKey,
            categoryFilter = selectedCategory,
            includeUnavailable = true,
            limit = limit,
            nowMs = nowProvider(),
        )

    fun availableCategoryCounts(): Map<CommandPaletteCategory, Int> {
        val hits =
            engine.search(
                items = indexedItems,
                query = query,
                scopeKey = currentSnapshot.scope.storageKey,
                categoryFilter = null,
                includeUnavailable = true,
                limit = Int.MAX_VALUE,
                nowMs = nowProvider(),
            )
        return hits.groupingBy { it.item.category }.eachCount()
    }

    fun submit(item: CommandPaletteItem): CommandPaletteDispatchResult {
        if (!item.isAvailable) {
            val reason = item.unavailableReason ?: "当前不可用"
            blockedNotice = reason
            return CommandPaletteDispatchResult.BlockedUnavailable(item, reason)
        }
        if (item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED) {
            pendingConfirmation = item
            return CommandPaletteDispatchResult.NeedsConfirmation(
                item = item,
                message = item.confirmationMessage ?: "确认执行「${item.title}」吗？",
            )
        }
        return executeNow(item)
    }

    fun confirmPending(): CommandPaletteDispatchResult? {
        val pending = pendingConfirmation ?: return null
        pendingConfirmation = null
        val live = indexedItems.firstOrNull { it.id == pending.id }
        if (live == null) {
            val reason = "该操作已失效，请重新核对后再试"
            blockedNotice = reason
            return CommandPaletteDispatchResult.BlockedUnavailable(pending, reason)
        }
        if (!live.isAvailable) {
            val reason = live.unavailableReason ?: "当前不可用"
            blockedNotice = reason
            return CommandPaletteDispatchResult.BlockedUnavailable(live, reason)
        }
        return executeNow(live)
    }

    fun dismissPendingConfirmation() {
        pendingConfirmation = null
    }

    private fun executeNow(item: CommandPaletteItem): CommandPaletteDispatchResult {
        usageTracker.recordUse(currentSnapshot.scope.storageKey, item.id, nowProvider())
        revision++
        visible = false
        blockedNotice = null
        onDispatchTarget(item.target, item)
        return CommandPaletteDispatchResult.Executed(item)
    }
}

@Immutable
internal data class CommandPaletteResultGroup(
    val title: String,
    val category: CommandPaletteCategory?,
    val hits: List<CommandPaletteSearchHit>,
)

internal fun groupCommandPaletteHits(
    hits: List<CommandPaletteSearchHit>,
    queryBlank: Boolean,
): List<CommandPaletteResultGroup> {
    if (hits.isEmpty()) return emptyList()
    if (queryBlank) {
        val active = hits.filter { it.item.category == CommandPaletteCategory.ACTIVE_RUN }
        val recent = hits.filter { it.item.category != CommandPaletteCategory.ACTIVE_RUN && it.usageCount > 0 }
        val suggested =
            hits.filter { it.item.category != CommandPaletteCategory.ACTIVE_RUN && it.usageCount == 0 }
        return buildList {
            if (active.isNotEmpty()) {
                add(CommandPaletteResultGroup("当前运行动作", CommandPaletteCategory.ACTIVE_RUN, active))
            }
            if (recent.isNotEmpty()) {
                add(CommandPaletteResultGroup("最近与常用", null, recent.take(8)))
            }
            if (suggested.isNotEmpty()) {
                add(CommandPaletteResultGroup("推荐直达", null, suggested.take(16)))
            }
        }
    }
    val orderedCategories = linkedMapOf<CommandPaletteCategory, MutableList<CommandPaletteSearchHit>>()
    for (hit in hits) {
        orderedCategories.getOrPut(hit.item.category) { mutableListOf() }.add(hit)
    }
    return orderedCategories.map { (category, groupHits) ->
        CommandPaletteResultGroup(
            title = "${category.labelZh} · ${category.labelEn}",
            category = category,
            hits = groupHits,
        )
    }
}

/**
 * Compact mobile-first trigger pill that can be embedded in chat headers, home search bars, or
 * long-press menus without pulling in heavy state.
 */
@Composable
internal fun CommandPaletteTriggerBar(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "搜索会话、模型、导出、设置或命令…",
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = HandTarget)
                .clip(shape)
                .background(scheme.surfaceContainerHigh, shape)
                .semantics {
                    contentDescription = "打开全局搜索与命令面板"
                    role = Role.Button
                }.clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("command-palette-trigger"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(
            name = AppIconName.Search,
            size = 18.dp,
            tint = scheme.onSurfaceVariant,
        )
        Text(
            text = placeholder,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        HermesTonalBadge(
            text = "命令",
            tone = HermesBadgeTone.Neutral,
            tabular = false,
        )
    }
}

/**
 * Modal bottom sheet presenting the Section G unified Global Search & Command Palette.
 * Uses touch-first chips, edge-peeking horizontal categories (no persistent scrollbar),
 * bilingual highlight matching, safe direct execution, and explicit confirmation dialogs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CommandPaletteSheet(
    controller: CommandPaletteController,
    modifier: Modifier = Modifier,
) {
    if (!controller.visible) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val focusRequester = remember { FocusRequester() }
    val hits =
        remember(controller.query, controller.selectedCategory, controller.visible, controller.revision) {
            controller.currentHits()
        }
    val categoryCounts =
        remember(controller.query, controller.visible, controller.revision) {
            controller.availableCategoryCounts()
        }
    val groups = remember(hits, controller.query) {
        groupCommandPaletteHits(hits, controller.query.isBlank())
    }

    LaunchedEffect(controller.visible) {
        if (controller.visible) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    ModalBottomSheet(
        onDismissRequest = controller::close,
        sheetState = sheetState,
        dragHandle = { HermesBottomSheetHandle() },
        containerColor = hermesSurfaceColor(HermesSurfaceLevel.Low),
        modifier = modifier.testTag("command-palette-sheet"),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CommandPaletteSearchInput(
                query = controller.query,
                onQueryChange = controller::onQueryChange,
                onSubmitFirst = {
                    hits.firstOrNull { it.item.isAvailable }?.let { controller.submit(it.item) }
                },
                focusRequester = focusRequester,
                resultCount = hits.size,
            )

            CommandPaletteCategoryStrip(
                selected = controller.selectedCategory,
                counts = categoryCounts,
                onSelect = controller::selectCategory,
            )

            controller.blockedNotice?.let { notice ->
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(LocalHermesSemanticColors.current.warningContainer)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = notice,
                        color = LocalHermesSemanticColors.current.onWarningContainer,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (groups.isEmpty()) {
                CommandPaletteEmptyResults(
                    query = controller.query,
                    onPickSuggestion = { controller.onQueryChange(it) },
                    onClear = {
                        controller.onQueryChange("")
                        controller.selectCategory(null)
                    },
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    groups.forEach { group ->
                        item(key = "header:${group.title}") {
                            Text(
                                text = group.title,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 10.dp, bottom = 4.dp, start = 4.dp),
                            )
                        }
                        itemsIndexed(
                            items = group.hits,
                            key = { _, hit -> "${group.title}:${hit.item.id}" },
                        ) { index, hit ->
                            CommandPaletteHitRow(
                                hit = hit,
                                index = index,
                                groupSize = group.hits.size,
                                onClick = { controller.submit(hit.item) },
                            )
                        }
                    }
                }
            }
        }
    }

    val confirmItem = controller.pendingConfirmation
    if (confirmItem != null) {
        AlertDialog(
            onDismissRequest = controller::dismissPendingConfirmation,
            title = { Text(confirmItem.title) },
            text = {
                Text(
                    confirmItem.confirmationMessage ?: "确认执行「${confirmItem.title}」吗？",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            dismissButton = {
                TextButton(onClick = controller::dismissPendingConfirmation) {
                    Text("取消")
                }
            },
            confirmButton = {
                TextButton(onClick = { controller.confirmPending() }) {
                    Text("确认执行")
                }
            },
        )
    }
}

@Composable
private fun CommandPaletteSearchInput(
    query: String,
    onQueryChange: (String) -> Unit,
    onSubmitFirst: () -> Unit,
    focusRequester: FocusRequester,
    resultCount: Int,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = HandTarget)
                .clip(shape)
                .background(scheme.surfaceContainerHighest, shape)
                .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(name = AppIconName.Search, size = 18.dp, tint = scheme.onSurfaceVariant)
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    text = "搜索模型、导出、会话、文件、技能、定时或 /命令…",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
                cursorBrush = SolidColor(scheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { onSubmitFirst() }),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .testTag("command-palette-input"),
            )
        }
        if (query.isNotEmpty()) {
            HermesTonalBadge(text = "$resultCount", tone = HermesBadgeTone.Primary)
            HermesIconButton(
                icon = AppIconName.Close,
                contentDescription = "清除搜索内容",
                onClick = { onQueryChange("") },
                compact = true,
                glyphSize = 18.dp,
            )
        }
    }
}

@Composable
private fun CommandPaletteCategoryStrip(
    selected: CommandPaletteCategory?,
    counts: Map<CommandPaletteCategory, Int>,
    onSelect: (CommandPaletteCategory?) -> Unit,
) {
    val visibleCategories =
        remember(counts) {
            CommandPaletteCategory.entries.filter { (counts[it] ?: 0) > 0 }
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HermesFilterChip(
            label = "全部",
            selected = selected == null,
            count = counts.values.sum().takeIf { it > 0 },
            onClick = { onSelect(null) },
        )
        visibleCategories.forEach { category ->
            HermesFilterChip(
                label = category.labelZh,
                selected = selected == category,
                count = counts[category],
                onClick = { onSelect(if (selected == category) null else category) },
            )
        }
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun CommandPaletteHitRow(
    hit: CommandPaletteSearchHit,
    index: Int,
    groupSize: Int,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val item = hit.item
    val shape = hermesSegmentedShape(index, groupSize)
    val container =
        if (item.isAvailable) {
            scheme.surfaceContainer
        } else {
            scheme.surfaceContainerLow.copy(alpha = 0.72f)
        }
    val titleColor = if (item.isAvailable) scheme.onSurface else scheme.onSurface.copy(alpha = 0.45f)
    val subtitleColor =
        if (item.isAvailable) scheme.onSurfaceVariant else scheme.onSurfaceVariant.copy(alpha = 0.55f)

    val titleAnnotated =
        remember(item.title, hit.titleHighlights, scheme.primary) {
            buildAnnotatedString {
                if (hit.titleHighlights.isEmpty()) {
                    append(item.title)
                } else {
                    var cursor = 0
                    for (span in hit.titleHighlights) {
                        val safeStart = span.start.coerceIn(cursor, item.title.length)
                        val safeEnd = span.endExclusive.coerceIn(safeStart, item.title.length)
                        if (safeStart > cursor) append(item.title.substring(cursor, safeStart))
                        withStyle(SpanStyle(color = scheme.primary, fontWeight = FontWeight.SemiBold)) {
                            append(item.title.substring(safeStart, safeEnd))
                        }
                        cursor = safeEnd
                    }
                    if (cursor < item.title.length) append(item.title.substring(cursor))
                }
            }
        }

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = HandTarget)
                .clip(shape)
                .background(container, shape)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("command-palette-hit:${item.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(
                        if (item.category == CommandPaletteCategory.ACTIVE_RUN) {
                            scheme.primaryContainer
                        } else {
                            scheme.surfaceContainerHighest
                        },
                    ),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                name = item.icon,
                size = 18.dp,
                tint =
                    when {
                        !item.isAvailable -> scheme.onSurfaceVariant.copy(alpha = 0.45f)
                        item.category == CommandPaletteCategory.ACTIVE_RUN -> scheme.onPrimaryContainer
                        else -> scheme.onSurfaceVariant
                    },
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = titleAnnotated,
                color = titleColor,
                fontSize = 14.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val displaySubtitle =
                item.unavailableReason ?: item.subtitle.ifBlank { item.englishTitle }
            if (displaySubtitle.isNotBlank()) {
                Text(
                    text = displaySubtitle,
                    color = subtitleColor,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when {
            !item.isAvailable ->
                HermesTonalBadge(text = "不可用", tone = HermesBadgeTone.Neutral, tabular = false)
            item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED ->
                HermesTonalBadge(text = "需确认", tone = HermesBadgeTone.Warning, tabular = false)
            item.badge != null ->
                HermesTonalBadge(text = item.badge, tone = HermesBadgeTone.Primary, tabular = false)
            item.safety == CommandPaletteExecutionSafety.DIRECT_SAFE ->
                HermesTonalBadge(text = "直达", tone = HermesBadgeTone.Secondary, tabular = false)
            else ->
                AppIcon(
                    name = AppIconName.ChevronRight,
                    size = 16.dp,
                    tint = scheme.onSurfaceVariant,
                )
        }
    }
}

@Composable
private fun CommandPaletteEmptyResults(
    query: String,
    onPickSuggestion: (String) -> Unit,
    onClear: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "没有找到与「$query」匹配的项目",
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = "试试搜索中英文关键词、别名或命令前缀",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("模型", "导出", "日志", "/new").forEach { suggestion ->
                HermesFilterChip(
                    label = suggestion,
                    selected = false,
                    onClick = { onPickSuggestion(suggestion) },
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        HermesButton(
            text = "重置筛选",
            onClick = onClear,
            style = HermesButtonStyle.Tonal,
        )
    }
}
