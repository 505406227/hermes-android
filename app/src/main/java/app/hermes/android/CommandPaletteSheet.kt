package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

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

    var confirmationNumber by androidx.compose.runtime.mutableLongStateOf(0L)
        private set

    var blockedNotice by mutableStateOf<String?>(null)
        private set

    var revision by mutableIntStateOf(0)
        private set

    private var currentSnapshot by mutableStateOf(CommandPaletteDataSourceSnapshot())
    private var indexedItems by mutableStateOf<List<CommandPaletteItem>>(emptyList())

    private var resumeQuery = false
    var position: Pair<Int, Int> = 0 to 0

    /** A stable search ID is not a stable authorization, object or confirmation. */
    private fun CommandPaletteItem.stillTargetsSession(current: CommandPaletteItem): Boolean =
        target == current.target &&
            scope == current.scope &&
            proof == current.proof &&
            safety == current.safety &&
            confirmationMessage == current.confirmationMessage

    fun reject(message: String) {
        visible = true
        blockedNotice = message
    }

    fun resumeResults() {
        resumeQuery = true
        pendingConfirmation = null
        blockedNotice = null
        visible = true
    }

    fun updateSnapshot(snapshot: CommandPaletteDataSourceSnapshot) {
        if (snapshot == currentSnapshot && indexedItems.isNotEmpty()) return
        val scopeChanged =
            currentSnapshot.scope.storageKey != snapshot.scope.storageKey ||
                currentSnapshot.scope.audience?.login != snapshot.scope.audience?.login ||
                currentSnapshot.scope.audience?.authentication != snapshot.scope.audience?.authentication
        if (scopeChanged && currentSnapshot.scope.accountId.isNotBlank()) {
            query = ""
            selectedCategory = null
            position = 0 to 0
            resumeQuery = false
        }
        currentSnapshot = snapshot
        indexedItems = CommandPaletteIndexBuilder.buildItems(snapshot)
        if (scopeChanged) {
            pendingConfirmation = null
            blockedNotice = null
        } else {
            val pending = pendingConfirmation
            if (pending != null) {
                val refreshed = indexedItems.singleOrNull { it.id == pending.id }
                if (refreshed == null || !refreshed.isAvailable || !pending.stillTargetsSession(refreshed)) {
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
        if (!resumeQuery || initialQuery.isNotEmpty() || initialCategory != null) {
            query = initialQuery
            selectedCategory = initialCategory
            position = 0 to 0
        }
        resumeQuery = false
        pendingConfirmation = null
        blockedNotice = null
        visible = true
    }

    fun close() {
        resumeQuery = false
        visible = false
        pendingConfirmation = null
        blockedNotice = null
    }

    fun onQueryChange(next: String) {
        if (query != next) {
            pendingConfirmation = null
            position = 0 to 0
        }
        query = next
        blockedNotice = null
    }

    fun selectCategory(category: CommandPaletteCategory?) {
        if (selectedCategory != category) {
            pendingConfirmation = null
            position = 0 to 0
        }
        selectedCategory = category
        blockedNotice = null
    }

    fun currentHits(limit: Int = Int.MAX_VALUE): List<CommandPaletteSearchHit> =
        engine.search(
            items = indexedItems,
            query = query,
            scopeKey = currentSnapshot.scope.storageKey,
            categoryFilter = selectedCategory,
            includeUnavailable = true,
            limit = limit,
            nowMs = nowProvider(),
        )

    /** One ranking pass serves both category counts and the lazy result list. Never
     * pre-truncate a provider, or keep stale hits clickable across a query change. */
    suspend fun allDisplayHits(): List<CommandPaletteSearchHit> {
        val index = indexedItems
        val text = query
        val owner = currentSnapshot.scope.storageKey
        return withContext(Dispatchers.Default) {
            engine
                .search(index, text, owner, limit = Int.MAX_VALUE, nowMs = nowProvider(), checkActive = { ensureActive() })
                .map { it.displayExcerpt() }
        }
    }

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
        if (item.isAvailable) {
            val current = indexedItems.singleOrNull { it.id == item.id }
            if (current == null || !current.isAvailable || !item.stillTargetsSession(current)) {
                val reason =
                    current?.unavailableReason ?: if (item.target is CommandPaletteTarget.RunActiveRunAction) {
                        "任务已变化。请重新选择。"
                    } else {
                        "内容或权限已变化。请重新选择。"
                    }
                blockedNotice = reason
                return CommandPaletteDispatchResult.BlockedUnavailable(item, reason)
            }
        }
        if (!item.isAvailable) {
            val reason = item.unavailableReason ?: "当前不可用"
            blockedNotice = reason
            return CommandPaletteDispatchResult.BlockedUnavailable(item, reason)
        }
        if (item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED) {
            confirmationNumber++
            pendingConfirmation = item
            return CommandPaletteDispatchResult.NeedsConfirmation(
                item = item,
                message = item.confirmationMessage ?: "确认执行「${item.title}」吗？",
            )
        }
        return executeNow(item)
    }

    fun confirmPending(
        reviewed: CommandPaletteItem? = pendingConfirmation,
        number: Long = confirmationNumber,
    ): CommandPaletteDispatchResult? {
        val pending = pendingConfirmation ?: return null
        if (number != confirmationNumber || reviewed != pending) return null
        pendingConfirmation = null
        val live = indexedItems.singleOrNull { it.id == pending.id }
        if (live == null || !pending.stillTargetsSession(live)) {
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

    fun dismissPendingConfirmation(number: Long = confirmationNumber) {
        if (number == confirmationNumber) pendingConfirmation = null
    }

    private fun executeNow(item: CommandPaletteItem): CommandPaletteDispatchResult {
        visible = false
        resumeQuery = true
        blockedNotice = null
        onDispatchTarget(item.target, item)
        blockedNotice?.let { return CommandPaletteDispatchResult.BlockedUnavailable(item, it) }
        if (item.category != CommandPaletteCategory.MESSAGE) {
            usageTracker.recordUse(currentSnapshot.scope.storageKey, item.id, nowProvider())
        }
        revision++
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
 * Modal bottom sheet presenting the Section G unified Global Search & Command Palette.
 * Uses touch-first chips, edge-peeking horizontal categories (no persistent scrollbar),
 * bilingual highlight matching, safe direct execution, and explicit confirmation dialogs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CommandPaletteSheet(
    controller: CommandPaletteController,
    modifier: Modifier = Modifier,
    onSearchHistory: ((String) -> Boolean)? = null,
    scopeLabel: String? = null,
    onRefresh: (() -> Unit)? = null,
) {
    if (!controller.visible) return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val focusRequester = remember { FocusRequester() }
    val query = controller.query
    val revision = controller.revision
    val category = controller.selectedCategory
    var ranked by remember(controller, query, revision) {
        mutableStateOf<List<CommandPaletteSearchHit>?>(null)
    }
    LaunchedEffect(controller, query, revision) {
        ranked = controller.allDisplayHits()
    }
    val hits =
        remember(ranked, category) {
            ranked.orEmpty().filter { category == null || it.item.category == category }
        }
    val categoryCounts = remember(ranked) { ranked.orEmpty().groupingBy { it.item.category }.eachCount() }
    LaunchedEffect(ranked, category) {
        if (category != null && !ranked.isNullOrEmpty() && category !in categoryCounts) controller.selectCategory(null)
    }
    val results = androidx.compose.runtime.key(query, category) { rememberLazyListState() }
    LaunchedEffect(query, category, ranked != null) {
        val (index, offset) = controller.position
        if (ranked != null && results.firstVisibleItemIndex == 0 && index > 0) {
            results.scrollToItem(index, offset)
        }
    }
    val groups =
        remember(hits, query, category) {
            groupCommandPaletteHits(hits, query.isBlank() && category == null)
        }

    fun submitVisible(item: CommandPaletteItem) {
        // An IME action or a final touch event can arrive between a state
        // update and recomposition. Never dispatch a row for an old query.
        if (controller.visible &&
            controller.pendingConfirmation == null &&
            controller.revision == revision &&
            controller.query == query &&
            controller.selectedCategory == category
        ) {
            controller.position = results.firstVisibleItemIndex to results.firstVisibleItemScrollOffset
            controller.submit(item)
        }
    }

    ModalBottomSheet(
        onDismissRequest = controller::close,
        sheetState = sheetState,
        dragHandle = { HermesBottomSheetHandle() },
        containerColor = hermesSurfaceColor(HermesSurfaceLevel.Low),
        modifier = modifier.testTag("command-palette-sheet"),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) {
            val enlarged = LocalDensity.current.fontScale >= 1.4f
            val dense = enlarged || maxWidth < 360.dp
            val scrollFilters = maxHeight < (if (enlarged) 300.dp else 220.dp)
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = if (dense) 12.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (dense) 6.dp else 10.dp),
            ) {
                CommandPaletteSearchInput(
                    query = query,
                    onQueryChange = controller::onQueryChange,
                    onSubmitFirst = {
                        if (query.isNotBlank()) {
                            groups
                                .asSequence()
                                .flatMap { it.hits.asSequence() }
                                .firstOrNull { it.item.isAvailable }
                                ?.let { submitVisible(it.item) }
                        }
                    },
                    focusRequester = focusRequester,
                    resultCount = if (dense) null else ranked?.let { hits.size },
                )
                // This effect belongs to the sheet window that owns the field.
                LaunchedEffect(focusRequester) { focusRequester.requestFocus() }

                if (!scrollFilters) {
                    CommandPaletteCategoryStrip(
                        selected = controller.selectedCategory,
                        counts = categoryCounts,
                        onSelect = controller::selectCategory,
                    )
                }
                val notice = controller.blockedNotice
                if (notice != null && !scrollFilters) {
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

                // Keep one bounded viewport through loading, no match and ready.
                // Otherwise the sheet collapses to one line between keystrokes
                // and its anchor moves under the keyboard and the user's finger.
                androidx.compose.runtime.key(query, category) {
                    LazyColumn(
                        state = results,
                        modifier = Modifier.fillMaxWidth().height(460.dp).testTag("command-palette-results"),
                        contentPadding = PaddingValues(bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (scrollFilters) {
                            item("filters") {
                                CommandPaletteCategoryStrip(
                                    selected = controller.selectedCategory,
                                    counts = categoryCounts,
                                    onSelect = controller::selectCategory,
                                )
                            }
                        }
                        if (notice != null && scrollFilters) {
                            item("notice") {
                                SettingsNoticeCard(text = notice, tone = HermesBadgeTone.Warning)
                            }
                        }
                        if (scopeLabel != null) {
                            item("scope") {
                                Text(
                                    scopeLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (onSearchHistory != null && query.isNotBlank()) {
                            item("all-history") {
                                TextButton(
                                    onClick = {
                                        if (controller.visible &&
                                            controller.pendingConfirmation == null &&
                                            query == controller.query &&
                                            revision == controller.revision &&
                                            category == controller.selectedCategory
                                        ) {
                                            controller.position = results.firstVisibleItemIndex to results.firstVisibleItemScrollOffset
                                            if (onSearchHistory(query)) controller.close()
                                        }
                                    },
                                ) { Text("查本机和当前实例中的对话") }
                            }
                        }
                        if (onRefresh != null && query.isBlank()) {
                            item("refresh") {
                                TextButton(onClick = onRefresh) { Text("刷新项目、计划和扩展") }
                            }
                        }
                        if (ranked == null) {
                            item(key = "searching") { ResponseWaitingDots(LocalPalette.current, "正在搜索") }
                        } else if (groups.isEmpty()) {
                            item(key = "empty") {
                                CommandPaletteEmptyResults(
                                    query = query,
                                    onPickSuggestion = { controller.onQueryChange(it) },
                                    onClear = {
                                        controller.onQueryChange("")
                                        controller.selectCategory(null)
                                    },
                                )
                            }
                        }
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
                                    dense = dense,
                                    onClick = { submitVisible(hit.item) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val confirmItem = controller.pendingConfirmation
    if (confirmItem != null) {
        val reviewNumber = controller.confirmationNumber
        AlertDialog(
            onDismissRequest = { controller.dismissPendingConfirmation(reviewNumber) },
            title = {
                Text(if (confirmItem.target is CommandPaletteTarget.SelectModel) "切换当前模型？" else confirmItem.title)
            },
            text = {
                Text(
                    confirmItem.confirmationMessage ?: "确认执行「${confirmItem.title}」吗？",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            dismissButton = {
                TextButton(onClick = { controller.dismissPendingConfirmation(reviewNumber) }) {
                    Text("取消")
                }
            },
            confirmButton = {
                TextButton(onClick = { controller.confirmPending(confirmItem, reviewNumber) }) {
                    Text(
                        when (confirmItem.target) {
                            is CommandPaletteTarget.SelectModel -> "确认切换"
                            is CommandPaletteTarget.RunSystemAction -> "打开"
                            else -> "确认执行"
                        },
                    )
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
    resultCount: Int?,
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
                    text = "搜索对话和功能",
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
                        .semantics { contentDescription = "搜索本机已载入的对话和功能" }
                        .testTag("command-palette-input"),
            )
        }
        if (query.isNotEmpty()) {
            if (resultCount != null) HermesTonalBadge(text = "$resultCount", tone = HermesBadgeTone.Primary)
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
        remember(counts, selected) {
            CommandPaletteCategory.entries.filter { it == selected || (counts[it] ?: 0) > 0 }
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
    dense: Boolean,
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
    val titleColor = if (item.isAvailable) scheme.onSurface else scheme.onSurfaceVariant
    val subtitleColor = scheme.onSurfaceVariant
    val badge =
        when {
            !item.isAvailable -> "不可用" to HermesBadgeTone.Neutral
            item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED -> "需确认" to HermesBadgeTone.Warning
            item.badge != null -> item.badge to HermesBadgeTone.Primary
            else -> null
        }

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
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines =
                    when {
                        item.category == CommandPaletteCategory.MESSAGE -> 4
                        dense -> 3
                        else -> 2
                    },
                overflow = TextOverflow.Ellipsis,
            )
            val displaySubtitle =
                item.unavailableReason ?: item.subtitle.ifBlank { item.englishTitle }
            if (displaySubtitle.isNotBlank()) {
                Text(
                    text = displaySubtitle,
                    color = subtitleColor,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines =
                        if (!item.isAvailable) {
                            Int.MAX_VALUE
                        } else if (dense) {
                            3
                        } else {
                            2
                        },
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (dense && badge != null) HermesTonalBadge(text = badge.first, tone = badge.second, tabular = false)
        }
        if (!dense) {
            when {
                badge != null -> HermesTonalBadge(text = badge.first, tone = badge.second, tabular = false)
                else ->
                    AppIcon(
                        name = AppIconName.ChevronRight,
                        size = 16.dp,
                        tint = scheme.onSurfaceVariant,
                    )
            }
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
            modifier = Modifier.horizontalScroll(rememberScrollState()),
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
