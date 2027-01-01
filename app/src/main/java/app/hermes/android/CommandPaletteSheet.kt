package app.hermes.android

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.LocalDate

internal enum class TopSearchQuestionFilter(
    val label: String,
) {
    All("全部"),
    QuestionsOnly("仅看提问"),
    Bookmarked("重点标记"),
}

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
 * Drives the Top-Bar Inline Expanding Search (in-chat search, question/bookmark filters,
 * cross-session search, and quick commands) with top-down results flow.
 */
internal class CommandPaletteController(
    private val usageTracker: CommandPaletteUsageTracker,
    private val context: Context? = null,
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

    var questionFilter by mutableStateOf(TopSearchQuestionFilter.All)
        private set

    var pendingConfirmation by mutableStateOf<CommandPaletteItem?>(null)
        private set

    var confirmationNumber by mutableLongStateOf(0L)
        private set

    var blockedNotice by mutableStateOf<String?>(null)
        private set

    var revision by mutableIntStateOf(0)
        private set

    var visibleResultCount by mutableStateOf<Int?>(null)
        internal set

    private var currentSnapshot by mutableStateOf(CommandPaletteDataSourceSnapshot())
    private var indexedItems by mutableStateOf<List<CommandPaletteItem>>(emptyList())

    // Changes to the visible selection do not require rebuilding or re-ranking the index.
    private var selectionVersion by mutableLongStateOf(0L)
    private var timelineViewVersion: Long = 0L
    private var lastTimelineKey: Pair<List<ConversationTimelineNode>, Boolean>? = null

    internal fun syncTimelineView(
        nodes: List<ConversationTimelineNode>,
        questionsOnlyReadingMode: Boolean,
    ) {
        val next = nodes to questionsOnlyReadingMode
        val prev = lastTimelineKey
        if (prev != null && prev != next) {
            timelineViewVersion++
        }
        lastTimelineKey = next
    }

    internal fun retainTimelineAccess(): () -> Boolean {
        val results = retainResultAccess()
        val timeline = timelineViewVersion
        return { results() && timelineViewVersion == timeline }
    }

    /** A tap may already be queued when the filter changes, even before Compose removes its old row. */
    internal fun retainResultAccess(): () -> Boolean {
        if (!visible || pendingConfirmation != null) return { false }
        val selection = selectionVersion
        val data = revision
        val confirmation = confirmationNumber
        return {
            visible &&
                pendingConfirmation == null &&
                selectionVersion == selection &&
                revision == data &&
                confirmationNumber == confirmation
        }
    }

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
        selectionVersion++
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
            questionFilter = TopSearchQuestionFilter.All
            position = 0 to 0
            resumeQuery = false
        }
        currentSnapshot = snapshot
        indexedItems = context?.let { CommandPaletteIndexBuilder.buildItems(snapshot, it) }.orEmpty()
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
        initialQuestionFilter: TopSearchQuestionFilter = TopSearchQuestionFilter.All,
    ) {
        selectionVersion++
        if (!resumeQuery ||
            initialQuery.isNotEmpty() ||
            initialCategory != null ||
            initialQuestionFilter != TopSearchQuestionFilter.All
        ) {
            query = initialQuery
            selectedCategory = if (initialQuestionFilter == TopSearchQuestionFilter.All) initialCategory else null
            questionFilter = initialQuestionFilter
            position = 0 to 0
        }
        resumeQuery = false
        pendingConfirmation = null
        blockedNotice = null
        visible = true
    }

    fun close() {
        selectionVersion++
        lastTimelineKey = null
        resumeQuery = false
        visible = false
        pendingConfirmation = null
        blockedNotice = null
        visibleResultCount = null
    }

    fun onQueryChange(next: String) {
        if (query != next) {
            selectionVersion++
            pendingConfirmation = null
            position = 0 to 0
        }
        query = next
        blockedNotice = null
    }

    fun selectCategory(category: CommandPaletteCategory?) {
        if (selectedCategory != category || questionFilter != TopSearchQuestionFilter.All) {
            selectionVersion++
            pendingConfirmation = null
            position = 0 to 0
        }
        selectedCategory = category
        questionFilter = TopSearchQuestionFilter.All
        blockedNotice = null
    }

    fun selectQuestionFilter(next: TopSearchQuestionFilter) {
        if (questionFilter != next || (next != TopSearchQuestionFilter.All && selectedCategory != null)) {
            selectionVersion++
            pendingConfirmation = null
            position = 0 to 0
        }
        questionFilter = next
        if (next != TopSearchQuestionFilter.All) {
            selectedCategory = null
        }
        blockedNotice = null
    }

    internal fun retainFirstSubmission(onSubmit: (() -> Unit)? = null): () -> Unit {
        val current = retainResultAccess()
        return { if (current()) (onSubmit ?: ::submitFirstAvailable)() }
    }

    // Bookmark state updates immediately. Do not let the departing row handle another event in the same frame.
    internal fun invalidateTimelineSelection() {
        selectionVersion++
    }

    private fun submitFirstAvailable() {
        if (!visible || pendingConfirmation != null || query.isBlank()) return
        if (questionFilter != TopSearchQuestionFilter.All) return
        val first = currentHits().firstOrNull { it.item.isAvailable } ?: return
        submit(first.item)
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
        selectionVersion++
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
            title = category.labelZh,
            category = category,
            hits = groupHits,
        )
    }
}

/**
 * Top-Bar inline search header bar matching [HermesTopBar] height & cutout insets:
 * Back arrow + auto-focused search input pill + optional hit count + clear button.
 */
@Composable
internal fun TopBarInlineSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
    onSubmitFirst: () -> Unit,
    modifier: Modifier = Modifier,
    compactHeight: Boolean = HermesDesign.windowProfile.metrics.isShortHeight,
    resultCount: Int? = null,
    focusRequester: FocusRequester = remember { FocusRequester() },
    autoFocus: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val sizes = HermesDesign.dimens.sizes
    val pillShape = RoundedCornerShape(22.dp)

    if (autoFocus) {
        LaunchedEffect(focusRequester) {
            focusRequester.requestFocus()
        }
    }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(scheme.surface)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .heightIn(min = if (compactHeight) sizes.minTouchTarget else sizes.topBarHeight)
                .padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        HermesIconButton(
            icon = AppIconName.Back,
            contentDescription = "关闭搜索",
            onClick = onClose,
            modifier = Modifier.testTag("topbar-search-back"),
        )
        Row(
            modifier =
                Modifier
                    .weight(1f)
                    .heightIn(min = 42.dp)
                    .clip(pillShape)
                    .background(scheme.surfaceContainerHighest, pillShape)
                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppIcon(name = AppIconName.Search, size = 18.dp, tint = scheme.onSurfaceVariant)
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = "搜索对话、提问和功能",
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
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSubmitFirst() }, onGo = { onSubmitFirst() }),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .semantics { contentDescription = "搜索对话、提问和功能" }
                            .testTag("command-palette-input"),
                )
            }
            if (query.isNotEmpty()) {
                if (resultCount != null) {
                    Box(modifier = Modifier.clearAndSetSemantics { contentDescription = "共 $resultCount 条结果" }) {
                        HermesTonalBadge(text = "$resultCount", tone = HermesBadgeTone.Primary)
                    }
                }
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
}

/**
 * Downward-flowing search & timeline-filter dropdown anchored directly below an inline-morphed
 * [TopBar]. Never pops from the bottom of the screen.
 */
@Composable
internal fun TopSearchDropdownPanel(
    controller: CommandPaletteController,
    modifier: Modifier = Modifier,
    onSearchHistory: ((String) -> Boolean)? = null,
    scopeLabel: String? = null,
    onRefresh: (() -> Unit)? = null,
    timelineNodes: List<ConversationTimelineNode> = emptyList(),
    questionsOnlyReadingMode: Boolean = false,
    onToggleQuestionsOnly: ((Boolean) -> Unit)? = null,
    onJumpToTimelineNode: ((ConversationTimelineNode) -> Unit)? = null,
    onToggleTimelineBookmark: ((ConversationTimelineNode) -> Unit)? = null,
) {
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val sheetShape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)

    if (controller.visible) {
        BackHandler { controller.close() }
    }

    AnimatedVisibility(
        visible = controller.visible,
        modifier = modifier.fillMaxSize().zIndex(20f),
        enter = if (reducedMotion) fadeIn(snap()) else fadeIn(tween(140)),
        exit = if (reducedMotion) fadeOut(snap()) else fadeOut(tween(120)),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.28f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = controller::close,
                    ),
        ) {
            AnimatedVisibility(
                visible = controller.visible,
                modifier = Modifier.align(Alignment.TopCenter),
                enter =
                    if (reducedMotion) {
                        fadeIn(snap())
                    } else {
                        expandVertically(tween(200), expandFrom = Alignment.Top) + fadeIn(tween(150))
                    },
                exit =
                    if (reducedMotion) {
                        fadeOut(snap())
                    } else {
                        shrinkVertically(tween(150), shrinkTowards = Alignment.Top) + fadeOut(tween(120))
                    },
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(sheetShape)
                            .background(scheme.surface, sheetShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            ).imePadding()
                            .testTag("command-palette-sheet"),
                ) {
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.45f))
                    TopSearchResultsBody(
                        controller = controller,
                        onSearchHistory = onSearchHistory,
                        scopeLabel = scopeLabel,
                        onRefresh = onRefresh,
                        timelineNodes = timelineNodes,
                        questionsOnlyReadingMode = questionsOnlyReadingMode,
                        onToggleQuestionsOnly = onToggleQuestionsOnly,
                        onJumpToTimelineNode = onJumpToTimelineNode,
                        onToggleTimelineBookmark = onToggleTimelineBookmark,
                    )
                }
            }
        }
    }

    CommandPaletteConfirmDialog(controller)
}

/**
 * Top-anchored inline expanding search overlay uniting in-chat search, timeline filters
 * (`全部` / `仅看提问` / `重点标记`), cross-session search, and quick commands.
 * Flows downward directly from the top bar — NEVER uses a bottom sheet.
 */
@Composable
internal fun CommandPaletteSheet(
    controller: CommandPaletteController,
    modifier: Modifier = Modifier,
    onSearchHistory: ((String) -> Boolean)? = null,
    scopeLabel: String? = null,
    onRefresh: (() -> Unit)? = null,
    timelineNodes: List<ConversationTimelineNode> = emptyList(),
    questionsOnlyReadingMode: Boolean = false,
    onToggleQuestionsOnly: ((Boolean) -> Unit)? = null,
    onJumpToTimelineNode: ((ConversationTimelineNode) -> Unit)? = null,
    onToggleTimelineBookmark: ((ConversationTimelineNode) -> Unit)? = null,
    includeTopBar: Boolean = true,
    applyStatusBarsPadding: Boolean = true,
) {
    if (!controller.visible) return
    val scheme = MaterialTheme.colorScheme
    val sheetShape = RoundedCornerShape(bottomStart = 24.dp, bottomEnd = 24.dp)
    val focusRequester = remember { FocusRequester() }

    BackHandler(enabled = controller.visible) { controller.close() }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .zIndex(30f)
                .background(Color.Black.copy(alpha = 0.28f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = controller::close,
                ),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .clip(sheetShape)
                    .background(scheme.surface, sheetShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ).then(if (applyStatusBarsPadding) Modifier.statusBarsPadding() else Modifier)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("command-palette-sheet"),
        ) {
            if (includeTopBar) {
                TopBarInlineSearchBar(
                    query = controller.query,
                    onQueryChange = controller::onQueryChange,
                    onClose = controller::close,
                    onSubmitFirst = controller.retainFirstSubmission(),
                    resultCount = controller.visibleResultCount,
                    focusRequester = focusRequester,
                    autoFocus = true,
                )
            }
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.45f))
            TopSearchResultsBody(
                controller = controller,
                onSearchHistory = onSearchHistory,
                scopeLabel = scopeLabel,
                onRefresh = onRefresh,
                timelineNodes = timelineNodes,
                questionsOnlyReadingMode = questionsOnlyReadingMode,
                onToggleQuestionsOnly = onToggleQuestionsOnly,
                onJumpToTimelineNode = onJumpToTimelineNode,
                onToggleTimelineBookmark = onToggleTimelineBookmark,
            )
        }
    }

    CommandPaletteConfirmDialog(controller)
}

@Composable
private fun TopSearchResultsBody(
    controller: CommandPaletteController,
    onSearchHistory: ((String) -> Boolean)?,
    scopeLabel: String?,
    onRefresh: (() -> Unit)?,
    timelineNodes: List<ConversationTimelineNode>,
    questionsOnlyReadingMode: Boolean,
    onToggleQuestionsOnly: ((Boolean) -> Unit)?,
    onJumpToTimelineNode: ((ConversationTimelineNode) -> Unit)?,
    onToggleTimelineBookmark: ((ConversationTimelineNode) -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val today = remember { LocalDate.now() }
    val query = controller.query
    val revision = controller.revision
    val category = controller.selectedCategory
    val questionFilter = controller.questionFilter

    var rankedState by remember(controller) {
        mutableStateOf<Pair<Pair<String, Int>, List<CommandPaletteSearchHit>>?>(null)
    }
    LaunchedEffect(controller.visible) {
        if (controller.visible) {
            onRefresh?.invoke()
        }
    }
    LaunchedEffect(controller, query, revision) {
        val computed = controller.allDisplayHits()
        rankedState = (query to revision) to computed
    }
    val ranked = rankedState?.takeIf { it.first == (query to revision) }?.second
    val hits =
        remember(ranked, category) {
            ranked.orEmpty().filter { category == null || it.item.category == category }
        }
    val categoryCounts = remember(ranked) { ranked.orEmpty().groupingBy { it.item.category }.eachCount() }
    LaunchedEffect(ranked, category) {
        if (category != null && !ranked.isNullOrEmpty() && category !in categoryCounts) {
            controller.selectCategory(null)
        }
    }

    val bookmarkedCount = remember(timelineNodes) { timelineNodes.count { it.bookmarked } }
    val filteredTimelineNodes =
        remember(timelineNodes, query, questionFilter) {
            if (questionFilter == TopSearchQuestionFilter.All) {
                emptyList()
            } else {
                filterTimelineNodes(
                    timelineNodes,
                    TimelineFilter(
                        query = query,
                        bookmarkedOnly = questionFilter == TopSearchQuestionFilter.Bookmarked,
                    ),
                )
            }
        }

    LaunchedEffect(questionFilter, hits.size, ranked, filteredTimelineNodes.size) {
        controller.visibleResultCount =
            if (questionFilter == TopSearchQuestionFilter.All) {
                ranked?.let { hits.size }
            } else {
                filteredTimelineNodes.size
            }
    }

    val results = key(query, category, questionFilter) { rememberLazyListState() }
    LaunchedEffect(query, category, questionFilter, ranked != null) {
        val (index, offset) = controller.position
        if (questionFilter == TopSearchQuestionFilter.All && ranked != null && results.firstVisibleItemIndex == 0 && index > 0) {
            results.scrollToItem(index, offset)
        }
    }
    val groups =
        remember(hits, query, category) {
            groupCommandPaletteHits(hits, query.isBlank() && category == null)
        }

    val retainsResults = controller.retainResultAccess()
    // Bookmarks and the reading mode can change without rebuilding the command index.
    controller.syncTimelineView(filteredTimelineNodes, questionsOnlyReadingMode)
    val currentQuestion = controller.retainTimelineAccess()

    fun submitVisible(item: CommandPaletteItem) {
        if (ranked != null && retainsResults()) {
            controller.position = results.firstVisibleItemIndex to results.firstVisibleItemScrollOffset
            controller.submit(item)
        }
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val enlarged = LocalDensity.current.fontScale >= 1.4f
        val dense = enlarged || maxWidth < 360.dp
        val scrollFilters = maxHeight < (if (enlarged) 260.dp else 190.dp)
        val listHeight =
            if (maxHeight.value.isFinite()) {
                (maxHeight * 0.72f).coerceIn(140.dp, 460.dp)
            } else {
                420.dp
            }

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = if (dense) 12.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (dense) 6.dp else 8.dp),
        ) {
            if (!scrollFilters) {
                Spacer(Modifier.height(2.dp))
                TopSearchFilterChipStrip(
                    questionFilter = questionFilter,
                    selectedCategory = category,
                    categoryCounts = categoryCounts,
                    questionCount = timelineNodes.size,
                    bookmarkedCount = bookmarkedCount,
                    onSelectQuestionFilter = controller::selectQuestionFilter,
                    onSelectCategory = controller::selectCategory,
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
                            .semantics { liveRegion = LiveRegionMode.Polite }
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

            // Keep one bounded downward-flowing viewport through loading, no match and ready.
            key(query, category, questionFilter) {
                LazyColumn(
                    state = results,
                    modifier = Modifier.fillMaxWidth().height(listHeight).testTag("command-palette-results"),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (scrollFilters) {
                        item("filters") {
                            TopSearchFilterChipStrip(
                                questionFilter = questionFilter,
                                selectedCategory = category,
                                categoryCounts = categoryCounts,
                                questionCount = timelineNodes.size,
                                bookmarkedCount = bookmarkedCount,
                                onSelectQuestionFilter = controller::selectQuestionFilter,
                                onSelectCategory = controller::selectCategory,
                            )
                        }
                    }
                    if (notice != null && scrollFilters) {
                        item("notice") {
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(LocalHermesSemanticColors.current.warningContainer)
                                        .semantics { liveRegion = LiveRegionMode.Polite }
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
                    }

                    if (questionFilter != TopSearchQuestionFilter.All) {
                        if (questionFilter == TopSearchQuestionFilter.QuestionsOnly && onToggleQuestionsOnly != null) {
                            item("questions-only-toggle") {
                                Row(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(bottom = 6.dp)
                                            .heightIn(min = HandTarget)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(
                                                if (questionsOnlyReadingMode) {
                                                    scheme.primaryContainer
                                                } else {
                                                    scheme.surfaceContainerLow
                                                },
                                            ).semantics {
                                                stateDescription = if (questionsOnlyReadingMode) "已开启" else "未开启"
                                            }.clickable(role = Role.Button) {
                                                if (currentQuestion()) {
                                                    onToggleQuestionsOnly(!questionsOnlyReadingMode)
                                                    controller.close()
                                                }
                                            }.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (questionsOnlyReadingMode) "正在仅看提问 · 点击恢复全部" else "在对话中仅看提问",
                                        style = MaterialTheme.typography.labelLarge,
                                        color =
                                            if (questionsOnlyReadingMode) {
                                                scheme.onPrimaryContainer
                                            } else {
                                                scheme.onSurface
                                            },
                                    )
                                    AppIcon(
                                        name = if (questionsOnlyReadingMode) AppIconName.Check else AppIconName.ChevronRight,
                                        size = 16.dp,
                                        tint =
                                            if (questionsOnlyReadingMode) {
                                                scheme.onPrimaryContainer
                                            } else {
                                                scheme.onSurfaceVariant
                                            },
                                    )
                                }
                            }
                        }

                        if (filteredTimelineNodes.isEmpty()) {
                            item("timeline-empty") {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text =
                                            when {
                                                timelineNodes.isEmpty() -> "当前对话还没有提问"
                                                questionFilter == TopSearchQuestionFilter.Bookmarked -> "还没有重点标记的提问"
                                                query.isNotBlank() -> "没有与「$query」匹配的提问"
                                                else -> "当前筛选下暂无提问"
                                            },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = scheme.onSurface,
                                    )
                                    if (questionFilter == TopSearchQuestionFilter.Bookmarked && timelineNodes.isNotEmpty()) {
                                        Text(
                                            text = "在「仅看提问」中点击星标，即可加入重点标记",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            item("timeline-header") {
                                Text(
                                    text =
                                        if (questionFilter == TopSearchQuestionFilter.Bookmarked) {
                                            "重点标记 · ${filteredTimelineNodes.size} 问"
                                        } else {
                                            "当前对话提问 · ${filteredTimelineNodes.size} 问"
                                        },
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier =
                                        Modifier
                                            .semantics { heading() }
                                            .padding(top = 6.dp, bottom = 4.dp, start = 4.dp),
                                )
                            }
                            itemsIndexed(
                                items = filteredTimelineNodes,
                                key = { _, node -> "timeline:${node.id}" },
                            ) { index, node ->
                                TopSearchTimelineNodeRow(
                                    node = node,
                                    index = index,
                                    groupSize = filteredTimelineNodes.size,
                                    today = today,
                                    onJump =
                                        if (onJumpToTimelineNode != null) {
                                            {
                                                if (currentQuestion()) {
                                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    onJumpToTimelineNode(node)
                                                    controller.close()
                                                }
                                            }
                                        } else {
                                            null
                                        },
                                    onToggleBookmark =
                                        if (onToggleTimelineBookmark != null) {
                                            {
                                                if (currentQuestion()) {
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    controller.invalidateTimelineSelection()
                                                    onToggleTimelineBookmark(node)
                                                }
                                            }
                                        } else {
                                            null
                                        },
                                )
                            }
                        }
                    } else {
                        if (onSearchHistory != null && query.isNotBlank()) {
                            item("all-history") {
                                TextButton(
                                    modifier = Modifier.heightIn(min = HandTarget),
                                    onClick = {
                                        if (retainsResults()) {
                                            controller.position = results.firstVisibleItemIndex to results.firstVisibleItemScrollOffset
                                            if (onSearchHistory(query)) controller.close()
                                        }
                                    },
                                ) { Text("查本机和当前实例中的对话") }
                            }
                        }
                        if (ranked == null) {
                            item(key = "searching") {
                                HermesShimmerList(
                                    count = 4,
                                    lines = 2,
                                    showLeadingCircle = true,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                )
                            }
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
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier =
                                        Modifier
                                            .semantics { heading() }
                                            .padding(top = 10.dp, bottom = 4.dp, start = 4.dp),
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
}

@Composable
private fun CommandPaletteConfirmDialog(controller: CommandPaletteController) {
    val confirmItem = controller.pendingConfirmation ?: return
    val reviewNumber = controller.confirmationNumber
    HermesConfirmDialog(
        title = if (confirmItem.target is CommandPaletteTarget.SelectModel) "切换当前模型？" else confirmItem.title,
        confirmLabel =
            when (confirmItem.target) {
                is CommandPaletteTarget.SelectModel -> "确认切换"
                is CommandPaletteTarget.RunSystemAction -> "打开"
                else -> "确认执行"
            },
        cancelLabel = "取消",
        onConfirm = { controller.confirmPending(confirmItem, reviewNumber) },
        onDismiss = { controller.dismissPendingConfirmation(reviewNumber) },
        body = {
            Text(
                confirmItem.confirmationMessage ?: "确认执行「${confirmItem.title}」吗？",
                modifier = Modifier.verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
}

@Composable
private fun TopSearchFilterChipStrip(
    questionFilter: TopSearchQuestionFilter,
    selectedCategory: CommandPaletteCategory?,
    categoryCounts: Map<CommandPaletteCategory, Int>,
    questionCount: Int,
    bookmarkedCount: Int,
    onSelectQuestionFilter: (TopSearchQuestionFilter) -> Unit,
    onSelectCategory: (CommandPaletteCategory?) -> Unit,
) {
    val visibleCategories =
        remember(categoryCounts, selectedCategory) {
            CommandPaletteCategory.entries.filter { it == selectedCategory || (categoryCounts[it] ?: 0) > 0 }
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .testTag("top-search-filter-chips"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HermesFilterChip(
            label = TopSearchQuestionFilter.All.label,
            selected = questionFilter == TopSearchQuestionFilter.All && selectedCategory == null,
            count = categoryCounts.values.sum().takeIf { it > 0 },
            onClick = {
                onSelectQuestionFilter(TopSearchQuestionFilter.All)
                onSelectCategory(null)
            },
        )
        HermesFilterChip(
            label = TopSearchQuestionFilter.QuestionsOnly.label,
            selected = questionFilter == TopSearchQuestionFilter.QuestionsOnly,
            count = questionCount.takeIf { it > 0 },
            onClick = {
                onSelectQuestionFilter(
                    if (questionFilter == TopSearchQuestionFilter.QuestionsOnly) {
                        TopSearchQuestionFilter.All
                    } else {
                        TopSearchQuestionFilter.QuestionsOnly
                    },
                )
            },
        )
        HermesFilterChip(
            label = TopSearchQuestionFilter.Bookmarked.label,
            selected = questionFilter == TopSearchQuestionFilter.Bookmarked,
            count = bookmarkedCount.takeIf { it > 0 },
            onClick = {
                onSelectQuestionFilter(
                    if (questionFilter == TopSearchQuestionFilter.Bookmarked) {
                        TopSearchQuestionFilter.All
                    } else {
                        TopSearchQuestionFilter.Bookmarked
                    },
                )
            },
        )
        visibleCategories.forEach { category ->
            HermesFilterChip(
                label = category.labelZh,
                selected = questionFilter == TopSearchQuestionFilter.All && selectedCategory == category,
                count = categoryCounts[category],
                onClick = {
                    onSelectCategory(if (selectedCategory == category) null else category)
                },
            )
        }
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun TopSearchTimelineNodeRow(
    node: ConversationTimelineNode,
    index: Int,
    groupSize: Int,
    today: LocalDate,
    onJump: (() -> Unit)?,
    onToggleBookmark: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = hermesSegmentedShape(index, groupSize)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = HandTarget)
                .clip(shape)
                .background(scheme.surfaceContainer, shape)
                .then(if (onJump != null) Modifier.clickable(role = Role.Button, onClick = onJump) else Modifier)
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)
                .testTag("top-search-question:${node.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "第 ${node.turnNumber} 问",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = scheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                if (node.dateKey != null) {
                    Text(
                        text =
                            buildString {
                                append(formatTimelineDateLabel(node.dateKey, today))
                                if (node.timeLabel.isNotEmpty()) {
                                    append(" · ")
                                    append(node.timeLabel)
                                }
                            },
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = scheme.onSurfaceVariant,
                    )
                }
                if (!node.loadedInTranscript) {
                    HermesTonalBadge(
                        text = "更早历史",
                        tone = HermesBadgeTone.Waiting,
                        tabular = false,
                    )
                }
            }
            Text(
                text = node.preview,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onToggleBookmark != null) {
            HermesIconButton(
                icon = if (node.bookmarked) AppIconName.StarFill else AppIconName.Star,
                contentDescription = if (node.bookmarked) "取消重点标记" else "标记为重点提问",
                compact = true,
                selected = node.bookmarked,
                tint = if (node.bookmarked) scheme.tertiary else scheme.onSurfaceVariant,
                glyphSize = 18.dp,
                onClick = onToggleBookmark,
            )
        }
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
            scheme.surfaceContainerLow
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
                .then(
                    if (!item.isAvailable) {
                        Modifier.semantics { stateDescription = "不可用" }
                    } else if (item.safety == CommandPaletteExecutionSafety.CONFIRM_REQUIRED) {
                        Modifier.semantics { stateDescription = "需确认" }
                    } else {
                        Modifier
                    },
                ).clickable(role = Role.Button, onClick = onClick)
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
            text = "试试搜索功能名称、中文或英文关键词，或输入 / 查找命令",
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
