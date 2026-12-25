package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesMiddleEllipsisText
import app.hermes.android.designsystem.HermesPeekHorizontalRow
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.HermesTopBar
import kotlinx.coroutines.launch

private enum class BatchFilter(
    val label: String,
) {
    All("全部"),
    Unread("未读"),
    Pinned("置顶"),
    Archived("已归档"),
}

private data class DirectoryDriftSignature(
    val title: String,
    val pinned: Boolean,
    val archived: Boolean,
    val running: Boolean,
)

private fun DirectorySession.driftSignature() =
    DirectoryDriftSignature(title = title, pinned = pinned, archived = archived, running = running)

private data class DrawerDriftSignature(
    val title: String,
    val pinned: Boolean,
    val archived: Boolean,
    val status: String?,
    val hasLocalDraft: Boolean,
)

private fun SessionSidebarItem.driftSignature() =
    DrawerDriftSignature(
        title = title,
        pinned = cloudPinned,
        archived = cloudArchived,
        status = status,
        hasLocalDraft = hasLocalDraft,
    )

private fun List<SessionSidebarItem>?.drawerDriftMap(access: SessionBatchAccess): Map<String, DrawerDriftSignature> =
    this
        ?.mapNotNull { item ->
            val key =
                item
                    .resolvedProfileName()
                    ?.let(access.owner)
                    ?.let { BatchTarget.from(item, it)?.key }
                    ?: return@mapNotNull null
            key to item.driftSignature()
        }?.toMap()
        .orEmpty()

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionBatchScreen(
    access: SessionBatchAccess,
    directory: List<DirectorySession> = emptyList(),
    fromDrawer: List<SessionSidebarItem>? = null,
    botLabels: Map<String, String> = emptyMap(),
    onClose: (Set<String>) -> Unit,
) {
    val controller =
        remember(access.controller, fromDrawer?.map { it.key }) {
            val targets =
                fromDrawer?.mapNotNull { item ->
                    item.resolvedProfileName()?.let(access.owner)?.let { BatchTarget.from(item, it) }
                } ?: directory.mapNotNull { row ->
                    row.storedSessionId
                        .sessionProfile()
                        ?.let(access.owner)
                        ?.let { BatchTarget.from(row, it) }
                }
            SessionBatchController(
                access,
                targets,
                selected = if (fromDrawer == null) emptySet() else targets.mapTo(mutableSetOf()) { it.key },
            )
        }
    val scope = rememberCoroutineScope()
    val colors = HermesDesign.colors
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles
    val metrics = HermesDesign.windowProfile.metrics
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    var activeFilter by remember(controller) { mutableStateOf(BatchFilter.All) }
    var selectedBot by remember(controller) { mutableStateOf<String?>(null) }
    var searchOpen by remember(controller) { mutableStateOf(false) }
    var query by remember(controller) { mutableStateOf("") }
    var moreSheetOpen by remember(controller) { mutableStateOf(false) }
    var inspectRowKey by remember(controller) { mutableStateOf<String?>(null) }
    var lastReviewedAction by remember(controller) { mutableStateOf<SessionBatchAction?>(null) }
    var deferredFailedKeys by remember(controller) { mutableStateOf<Set<String>>(emptySet()) }
    var reviewCycle by remember(controller) { mutableIntStateOf(0) }
    var latchedDriftReason by remember(controller) { mutableStateOf<String?>(null) }
    var baselineDirectory by remember(controller) {
        mutableStateOf(directory.associate { it.storedSessionId to it.driftSignature() })
    }
    var baselineDrawer by remember(controller) {
        mutableStateOf(fromDrawer.drawerDriftMap(access))
    }

    val action = controller.reviewing
    val drawer = fromDrawer != null
    val keys = controller.keys
    val selected = controller.selection
    val visibleKeys = controller.visibleKeys
    val canSelect = action == null && !controller.busy

    LaunchedEffect(action, reviewCycle) {
        if (action == null) latchedDriftReason = null
    }

    fun dismissIme() {
        keyboard?.hide()
        focusManager.clearFocus(force = true)
    }

    fun restoreDeferredFailed() {
        if (deferredFailedKeys.isEmpty()) return
        val toRestore = deferredFailedKeys
        deferredFailedKeys = emptySet()
        for (k in toRestore) {
            val row = controller.rows[k] ?: continue
            if (k !in controller.selection && row.phase != BatchPhase.Applied && row.phase != BatchPhase.Deleted) {
                controller.toggle(k)
            }
        }
    }

    fun handleBackToSelection() {
        latchedDriftReason = null
        controller.backToSelection()
        restoreDeferredFailed()
    }

    fun startReview(targetAction: SessionBatchAction) {
        dismissIme()
        moreSheetOpen = false
        reviewCycle++
        latchedDriftReason = null
        baselineDirectory = directory.associate { it.storedSessionId to it.driftSignature() }
        baselineDrawer = fromDrawer.drawerDriftMap(access)
        lastReviewedAction = targetAction
        scope.launch { controller.review(targetAction) }
    }

    val currentDirectoryMap = remember(directory) { directory.associate { it.storedSessionId to it.driftSignature() } }
    val currentDrawerMap = remember(fromDrawer, access) { fromDrawer.drawerDriftMap(access) }

    fun isRowAccessible(
        row: BatchRow,
        currentAction: SessionBatchAction?,
    ): Boolean {
        if (!controller.visible(row)) return false
        val checkAction = currentAction ?: if (drawer) SessionBatchAction.DELETE else SessionBatchAction.ARCHIVE
        return access.permitted(row.target, checkAction, false)
    }

    fun computeReviewDriftReason(): String? {
        val currentAction = controller.reviewing ?: return null
        if (controller.busy) return null
        val preparedRows = controller.prepared.mapNotNull { controller.rows[it] }
        val accessDrift =
            preparedRows.any { row ->
                !isRowAccessible(row, currentAction) ||
                    (row.snapshot != null && row.snapshot.target != row.target) ||
                    (row.reviewRoute != null && access.route(row.target) != row.reviewRoute) ||
                    !access.permitted(row.target, currentAction, true) ||
                    access.blocked(row.target, row.segments, currentAction, controller.keepPinned) != null
            }
        val directoryDrift =
            !drawer &&
                directory.isNotEmpty() &&
                preparedRows.any { row ->
                    val prev = baselineDirectory[row.target.key] ?: return@any false
                    val now = currentDirectoryMap[row.target.key]
                    now == null || now != prev
                }
        val drawerDrift =
            drawer &&
                fromDrawer != null &&
                preparedRows.any { row ->
                    val prev = baselineDrawer[row.target.key] ?: return@any false
                    val now = currentDrawerMap[row.target.key]
                    now == null || now != prev
                }
        return when {
            accessDrift -> "权限、连接或保护条件已变化，请重新核对后再确认。"
            directoryDrift || drawerDrift -> "列表中的对话状态已更新，请重新核对后再确认。"
            else -> null
        }
    }

    fun runConfirm(targetAction: SessionBatchAction) {
        dismissIme()
        if (controller.reviewing != targetAction || latchedDriftReason != null || computeReviewDriftReason() != null) return
        lastReviewedAction = targetAction
        scope.launch {
            controller.confirm()
            restoreDeferredFailed()
        }
    }

    fun retryFailedKeys(
        targetKeys: List<String>,
        targetAction: SessionBatchAction,
        isolate: Boolean,
    ) {
        if (controller.busy || targetKeys.isEmpty()) return
        dismissIme()
        if (controller.reviewing != null) controller.backToSelection()
        val keepDeferred =
            if (isolate) {
                (controller.selection - targetKeys.toSet()).filterTo(mutableSetOf()) { k ->
                    controller.rows[k]?.phase == BatchPhase.Rejected
                }
            } else {
                emptySet()
            }
        deferredFailedKeys = keepDeferred
        controller.selectAll(true)
        for (k in targetKeys) {
            if (k !in controller.selection) controller.toggle(k)
        }
        if (controller.selection.isNotEmpty()) {
            startReview(targetAction)
        } else {
            restoreDeferredFailed()
        }
    }

    val back: () -> Unit = {
        when {
            controller.busy -> controller.stop()
            moreSheetOpen -> moreSheetOpen = false
            inspectRowKey != null -> inspectRowKey = null
            controller.reviewing != null -> handleBackToSelection()
            searchOpen || query.isNotEmpty() -> {
                dismissIme()
                query = ""
                searchOpen = false
            }
            else -> onClose(keys.filterTo(mutableSetOf()) { controller.rows[it]?.phase == BatchPhase.Deleted })
        }
    }

    val sameNames =
        remember(controller) {
            keys
                .groupingBy {
                    controller.rows
                        .getValue(it)
                        .target
                        .let { t -> t.profile to t.title }
                }.eachCount()
                .filterValues { it > 1 }
                .keys
        }
    val distinctProfiles =
        remember(controller) {
            keys
                .map {
                    controller.rows
                        .getValue(it)
                        .target.profile
                }.distinct()
        }
    val listing = rememberLazyListState()
    val reviewingList = if (action != null) rememberLazyListState() else null

    val filteredKeys by remember(visibleKeys, activeFilter, selectedBot, query, action) {
        derivedStateOf {
            if (action != null) {
                visibleKeys
            } else {
                val q = query.trim()
                visibleKeys.filter { key ->
                    val row = controller.rows[key] ?: return@filter false
                    val botOk = selectedBot == null || row.target.profile == selectedBot
                    val statusOk =
                        when (activeFilter) {
                            BatchFilter.All -> true
                            BatchFilter.Unread -> effectiveRowUnread(row) == true
                            BatchFilter.Pinned -> effectiveRowPinned(row)
                            BatchFilter.Archived -> effectiveRowArchived(row)
                        }
                    val queryOk =
                        q.isEmpty() ||
                            (row.snapshot?.title ?: row.target.title).contains(q, ignoreCase = true) ||
                            row.target.id.contains(q, ignoreCase = true) ||
                            row.target.profile.contains(q, ignoreCase = true)
                    botOk && statusOk && queryOk
                }
            }
        }
    }

    val failedRetryKeys by remember(keys) {
        derivedStateOf {
            keys.filter { key ->
                val row = controller.rows[key] ?: return@filter false
                row.phase == BatchPhase.Rejected && isRowAccessible(row, lastReviewedAction)
            }
        }
    }

    val liveDriftReason = computeReviewDriftReason()
    SideEffect {
        if (action != null && liveDriftReason != null && latchedDriftReason == null) {
            latchedDriftReason = liveDriftReason
        }
    }
    val reviewDriftReason = if (action != null) latchedDriftReason ?: liveDriftReason else null

    val selectedRows by remember(selected, keys) {
        derivedStateOf { keys.filter { it in selected }.mapNotNull { controller.rows[it] } }
    }

    WorkspaceDialog(onClose = back) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.alignInBatchWindow().imePadding().testTag("session-batch"),
            ) {
                HermesTopBar(
                    title =
                        when {
                            action != null -> "核对${action.label}"
                            drawer -> "删除对话"
                            selected.isNotEmpty() -> "已选 ${selected.size} 项"
                            else -> "批量管理对话"
                        },
                    compactHeight = metrics.isShortHeight,
                    navigation = {
                        HermesIconTouchButton(
                            icon = HermesIcon.Back,
                            contentDescription = if (controller.busy) "停止并保留当前进度" else "返回",
                            onClick = back,
                        )
                    },
                    trailingExtra = {
                        if (canSelect && keys.isNotEmpty()) {
                            HermesIconTouchButton(
                                icon = if (searchOpen || query.isNotEmpty()) HermesIcon.Close else HermesIcon.Search,
                                contentDescription = if (searchOpen || query.isNotEmpty()) "清除并收起搜索" else "搜索对话",
                                selected = searchOpen || query.isNotEmpty(),
                                onClick = {
                                    if (searchOpen || query.isNotEmpty()) {
                                        dismissIme()
                                        query = ""
                                        searchOpen = false
                                    } else {
                                        searchOpen = true
                                    }
                                },
                            )
                        }
                    },
                )

                LazyColumn(
                    state = reviewingList ?: listing,
                    modifier = Modifier.fillMaxWidth().weight(1f).testTag("session-batch-list"),
                    contentPadding = PaddingValues(horizontal = dimens.spacing.lg, vertical = dimens.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(dimens.spacing.sm),
                ) {
                    if (canSelect && keys.isNotEmpty() && (searchOpen || query.isNotEmpty())) {
                        item(key = "batch:search") {
                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                placeholder = { Text("按标题、编号或 Bot 筛选", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = {
                                    HermesIconGlyph(
                                        icon = HermesIcon.Search,
                                        contentDescription = null,
                                        size = dimens.sizes.iconMedium,
                                    )
                                },
                                trailingIcon = {
                                    if (query.isNotEmpty()) {
                                        HermesIconTouchButton(
                                            icon = HermesIcon.Close,
                                            contentDescription = "清空搜索词",
                                            onClick = { query = "" },
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { dismissIme() }),
                            )
                        }
                    }

                    if (canSelect && keys.isNotEmpty()) {
                        item(key = "batch:filters") {
                            HermesPeekHorizontalRow(
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                                itemSpacing = dimens.spacing.sm,
                            ) {
                                BatchFilter.entries.forEach { filter ->
                                    HermesFilterChip(
                                        label = filter.label,
                                        selected = activeFilter == filter,
                                        onClick = { activeFilter = filter },
                                        modifier = Modifier.heightIn(min = dimens.sizes.minTouchTarget),
                                    )
                                }
                                if (distinctProfiles.size >= 2) {
                                    distinctProfiles.forEach { profile ->
                                        val botLabel = botLabels[profile]?.takeIf(String::isNotBlank) ?: profile
                                        HermesFilterChip(
                                            label = botLabel,
                                            selected = selectedBot == profile,
                                            onClick = { selectedBot = if (selectedBot == profile) null else profile },
                                            modifier = Modifier.heightIn(min = dimens.sizes.minTouchTarget),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    val missing = (fromDrawer?.size ?: 0) - keys.size
                    if (action == null && missing > 0) {
                        item(key = "batch:missing") {
                            HermesStateBanner(
                                title = "$missing 项无法核对",
                                subtitle = "请返回并刷新列表。",
                                tone = HermesStateTone.Warn,
                                icon = HermesIcon.Info,
                            )
                        }
                    }

                    if (action != null) {
                        item(key = "batch:review-banners") {
                            val reviewedRows = visibleKeys.mapNotNull { controller.rows[it] }
                            val preparedRows = controller.prepared.mapNotNull { controller.rows[it] }
                            SessionBatchReviewBanners(
                                action = action,
                                keepPinned = controller.keepPinned,
                                busy = controller.busy,
                                reviewedRows = reviewedRows,
                                preparedRows = preparedRows,
                                driftReason = reviewDriftReason,
                                onToggleProtectAndReverify = {
                                    if (!controller.busy) {
                                        val nextProtect = !controller.keepPinned
                                        controller.backToSelection()
                                        controller.protectPinned(nextProtect)
                                        startReview(action)
                                    }
                                },
                                onReverify = {
                                    if (!controller.busy) {
                                        controller.backToSelection()
                                        startReview(action)
                                    }
                                },
                                onRetryFailed = {
                                    val failed = reviewedRows.filter { it.phase == BatchPhase.Rejected }.map { it.target.key }
                                    retryFailedKeys(failed, action, isolate = false)
                                },
                            )
                        }
                    } else if (canSelect) {
                        val reversible = controller.lastChange.count { controller.rows[it]?.undo != null }
                        if (reversible > 0) {
                            item(key = "batch:undo-banner") {
                                HermesStateBanner(
                                    title = "已应用上次修改",
                                    subtitle = "如需恢复可撤销本次变更。",
                                    tone = HermesStateTone.Ok,
                                    icon = HermesIcon.Check,
                                    actions =
                                        listOf(
                                            HermesBannerAction(
                                                label = "撤销上次修改（$reversible 条）",
                                                emphasized = true,
                                                onClick = { scope.launch { controller.undoLast() } },
                                            ),
                                        ),
                                )
                            }
                        }
                        val retryAction = lastReviewedAction
                        if (failedRetryKeys.isNotEmpty() && retryAction != null) {
                            item(key = "batch:partial-retry") {
                                HermesStateBanner(
                                    title = "${failedRetryKeys.size} 项未完成",
                                    subtitle = "已完成项目不会重复执行，可仅重试失败项。",
                                    tone = HermesStateTone.Error,
                                    icon = HermesIcon.Refresh,
                                    actions =
                                        listOf(
                                            HermesBannerAction(
                                                label = "仅重试失败项（${failedRetryKeys.size}）",
                                                emphasized = true,
                                                destructive = true,
                                                icon = HermesIcon.Refresh,
                                                onClick = { retryFailedKeys(failedRetryKeys, retryAction, isolate = false) },
                                            ),
                                        ),
                                )
                            }
                        }
                    }

                    if (keys.isNotEmpty()) {
                        item(key = "batch:summary") {
                            val isFiltered = activeFilter != BatchFilter.All || selectedBot != null || query.isNotBlank()
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    if (action != null) {
                                        "本次核对 ${visibleKeys.size} 条 · 待确认 ${controller.prepared.size} 条"
                                    } else {
                                        "已选 ${selected.size} · 已完成 ${controller.completed.size}"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                )
                                if (canSelect) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val selectLabel =
                                            when {
                                                isFiltered -> "全选当前"
                                                keys.size > MAX_BULK_DELETE_BATCH -> "选前 $MAX_BULK_DELETE_BATCH 条"
                                                else -> "全选"
                                            }
                                        HermesButton(
                                            selectLabel,
                                            {
                                                if (!isFiltered) {
                                                    controller.selectAll(false)
                                                } else {
                                                    for (k in filteredKeys) {
                                                        if (k !in controller.selection) controller.toggle(k)
                                                    }
                                                }
                                            },
                                            style = HermesButtonStyle.Text,
                                            maxLines = 2,
                                        )
                                        if (selected.isNotEmpty()) {
                                            HermesButton(
                                                "清空选择",
                                                { controller.selectAll(true) },
                                                style = HermesButtonStyle.Text,
                                                maxLines = 2,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (keys.isEmpty()) {
                        item(key = "batch:empty") {
                            HermesEmptyState(
                                icon = HermesIcon.Chat,
                                title = "没有可管理的对话",
                                description = "请先打开 Bot 的对话列表。",
                            )
                        }
                    } else if (filteredKeys.isEmpty() && action == null) {
                        item(key = "batch:filtered-empty") {
                            HermesEmptyState(
                                icon = HermesIcon.Search,
                                title = "没有符合筛选的对话",
                                description = "可重置筛选条件查看全部对话。",
                                primaryAction =
                                    HermesBannerAction("查看全部") {
                                        activeFilter = BatchFilter.All
                                        selectedBot = null
                                        query = ""
                                    },
                            )
                        }
                    } else {
                        items(filteredKeys, key = { it }) { key ->
                            val row = controller.rows.getValue(key)
                            val visible = isRowAccessible(row, action)
                            val enabled = canSelect && row.phase != BatchPhase.Deleted && (visible || key in selected)
                            val retryTargetAction = action ?: lastReviewedAction
                            BatchSelectionRow(
                                row = row,
                                visible = visible,
                                selected = key in selected,
                                enabled = enabled,
                                reviewing = action != null,
                                isDeleteReview = action == SessionBatchAction.DELETE,
                                toggle = { controller.toggle(key) },
                                sameName = (row.target.profile to row.target.title) in sameNames,
                                onUndo = { scope.launch { controller.undo(key) } },
                                onRetry =
                                    if (visible &&
                                        row.phase == BatchPhase.Rejected &&
                                        !controller.busy &&
                                        retryTargetAction != null
                                    ) {
                                        { retryFailedKeys(listOf(key), retryTargetAction, isolate = true) }
                                    } else {
                                        null
                                    },
                                onInspect = { if (isRowAccessible(row, action)) inspectRowKey = key },
                            )
                        }
                    }
                }

                if (controller.busy || action != null || selected.isNotEmpty()) {
                    Surface(
                        color = colors.surfaceContainer,
                        tonalElevation = dimens.elevation.card,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
                        ) {
                            HorizontalDivider(color = colors.outlineVariant)
                            BatchBottomActionBar(
                                busy = controller.busy,
                                stopping = controller.stopping,
                                action = action,
                                drawer = drawer,
                                keepPinned = controller.keepPinned,
                                preparedCount = controller.prepared.size,
                                selectedRows = selectedRows,
                                driftBlocked = reviewDriftReason != null,
                                wideLayout = metrics.viewportWidthDp >= 600 && !metrics.isLargeFont,
                                compactHeight = metrics.isShortHeight,
                                onStop = controller::stop,
                                onBackToSelection = ::handleBackToSelection,
                                onConfirm = { if (action != null) runConfirm(action) },
                                onReview = ::startReview,
                                onToggleKeepPinned = controller::protectPinned,
                                onOpenMore = {
                                    dismissIme()
                                    moreSheetOpen = true
                                },
                            )
                        }
                    }
                }
            }

            val accessibleSelectedRows = selectedRows.filter { isRowAccessible(it, null) }
            LaunchedEffect(moreSheetOpen, accessibleSelectedRows.size) {
                if (moreSheetOpen && accessibleSelectedRows.isEmpty()) {
                    moreSheetOpen = false
                }
            }
            if (moreSheetOpen && canSelect && accessibleSelectedRows.isNotEmpty() && !drawer) {
                SessionBatchMoreSheet(
                    selectedRows = accessibleSelectedRows,
                    keepPinned = controller.keepPinned,
                    onToggleKeepPinned = controller::protectPinned,
                    onAction = ::startReview,
                    onDismiss = { moreSheetOpen = false },
                )
            }

            val inspectRow =
                inspectRowKey?.let { key ->
                    controller.rows[key]?.takeIf { isRowAccessible(it, action) }
                }
            LaunchedEffect(inspectRowKey, inspectRow) {
                if (inspectRowKey != null && inspectRow == null) {
                    inspectRowKey = null
                }
            }
            if (inspectRow != null) {
                SessionBatchObjectInspectDialog(
                    row = inspectRow,
                    action = action,
                    isDelete = action == SessionBatchAction.DELETE || drawer,
                    driftReason = reviewDriftReason,
                    onDismiss = { inspectRowKey = null },
                    botLabels = botLabels,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchBottomActionBar(
    busy: Boolean,
    stopping: Boolean,
    action: SessionBatchAction?,
    drawer: Boolean,
    keepPinned: Boolean,
    preparedCount: Int,
    selectedRows: List<BatchRow>,
    driftBlocked: Boolean,
    wideLayout: Boolean,
    compactHeight: Boolean,
    onStop: () -> Unit,
    onBackToSelection: () -> Unit,
    onConfirm: () -> Unit,
    onReview: (SessionBatchAction) -> Unit,
    onToggleKeepPinned: (Boolean) -> Unit,
    onOpenMore: () -> Unit,
) {
    val colors = HermesDesign.colors
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = dimens.spacing.lg,
                    vertical = if (compactHeight) dimens.spacing.xs else dimens.spacing.sm,
                ).semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
    ) {
        if (busy) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesButton(
                    if (stopping) "正在停止" else "停止后续操作",
                    onStop,
                    enabled = !stopping,
                    maxLines = 2,
                )
            }
        } else if (action != null) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(dimens.spacing.sm, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
            ) {
                HermesButton(
                    "重新选择",
                    onBackToSelection,
                    style = HermesButtonStyle.Text,
                    maxLines = 2,
                )
                if (preparedCount != 0) {
                    HermesButton(
                        "确认${action.label}（$preparedCount 条）",
                        onConfirm,
                        style = if (action == SessionBatchAction.DELETE) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                        enabled = !driftBlocked,
                        maxLines = 2,
                    )
                }
            }
        } else if (drawer) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
            ) {
                Row(
                    modifier =
                        Modifier
                            .heightIn(min = dimens.sizes.minTouchTarget)
                            .toggleable(keepPinned, role = Role.Checkbox, onValueChange = onToggleKeepPinned),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dimens.spacing.sm),
                ) {
                    Checkbox(keepPinned, onCheckedChange = null)
                    Text("删除时保留置顶对话", style = styles.bannerBody, color = colors.onSurface)
                }
                HermesButton(
                    "核对要删除的对话",
                    { onReview(SessionBatchAction.DELETE) },
                    style = HermesButtonStyle.Danger,
                    enabled = selectedRows.isNotEmpty(),
                    maxLines = 2,
                    modifier = if (compactHeight || wideLayout) Modifier else Modifier.fillMaxWidth(),
                )
            }
        } else {
            val primaryArchive =
                if (selectedRows.isNotEmpty() && selectedRows.all { effectiveRowArchived(it) }) {
                    SessionBatchAction.UNARCHIVE
                } else {
                    SessionBatchAction.ARCHIVE
                }
            val contextualPin =
                if (selectedRows.any { !effectiveRowPinned(it) }) SessionBatchAction.PIN else SessionBatchAction.UNPIN
            val contextualRead =
                if (selectedRows.any { effectiveRowUnread(it) != false }) SessionBatchAction.MARK_READ else SessionBatchAction.MARK_UNREAD

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(dimens.spacing.sm, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
            ) {
                if (wideLayout) {
                    HermesButton(
                        contextualPin.label,
                        { onReview(contextualPin) },
                        style = HermesButtonStyle.Text,
                        maxLines = 2,
                    )
                    HermesButton(
                        contextualRead.label,
                        { onReview(contextualRead) },
                        style = HermesButtonStyle.Text,
                        maxLines = 2,
                    )
                    HermesButton(
                        SessionBatchAction.DELETE.label,
                        { onReview(SessionBatchAction.DELETE) },
                        style = HermesButtonStyle.Text,
                        destructive = true,
                        maxLines = 2,
                    )
                }
                HermesButton(
                    primaryArchive.label,
                    { onReview(primaryArchive) },
                    style = HermesButtonStyle.Primary,
                    maxLines = 2,
                )
                HermesButton(
                    "更多",
                    onOpenMore,
                    style = HermesButtonStyle.Tonal,
                    maxLines = 2,
                )
            }
        }
    }
}

private fun Modifier.alignInBatchWindow(): Modifier = this.then(Modifier.widthIn(max = 760.dp).fillMaxSize())

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchSelectionRow(
    row: BatchRow,
    visible: Boolean,
    selected: Boolean,
    enabled: Boolean,
    reviewing: Boolean,
    isDeleteReview: Boolean,
    toggle: () -> Unit,
    sameName: Boolean,
    onUndo: () -> Unit,
    onRetry: (() -> Unit)?,
    onInspect: () -> Unit,
) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles
    val reviewed = row.snapshot
    val rowShape = RoundedCornerShape(dimens.radii.card)
    val isPendingDelete = isDeleteReview && row.phase == BatchPhase.Reviewed
    val containerColor =
        when {
            isPendingDelete ->
                semantic.dangerContainer.copy(alpha = 0.24f)
            row.phase == BatchPhase.Rejected || row.phase == BatchPhase.Unconfirmed ->
                semantic.warningContainer.copy(alpha = 0.30f)
            !reviewing && selected ->
                colors.primaryContainer.copy(alpha = 0.42f)
            else ->
                colors.surfaceContainerLow
        }
    val borderColor =
        when {
            isPendingDelete -> semantic.danger.copy(alpha = 0.5f)
            row.phase == BatchPhase.Rejected || row.phase == BatchPhase.Unconfirmed -> semantic.warning.copy(alpha = 0.6f)
            !reviewing && selected -> colors.primary.copy(alpha = 0.5f)
            else -> colors.outlineVariant.copy(alpha = 0.6f)
        }

    val title = (reviewed?.title ?: row.target.title).ifBlank { "未命名对话" }
    var expanded by remember(title, reviewing) { mutableStateOf(false) }
    var truncated by remember(title, reviewing) { mutableStateOf(false) }
    var idExpanded by remember(row.target.id, reviewing) { mutableStateOf(false) }
    val mustShowFullId = reviewing || sameName || truncated || isPendingDelete
    val showCollapsedLongId = visible && !mustShowFullId && !idExpanded && row.target.id.length > 16
    val canInspectObject = visible && (isPendingDelete || sameName || truncated)

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(rowShape)
                .background(containerColor, rowShape)
                .border(1.dp, borderColor, rowShape)
                .padding(horizontal = dimens.spacing.md, vertical = dimens.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .then(
                    if (reviewing) {
                        Modifier
                    } else {
                        Modifier.toggleable(
                            value = selected,
                            enabled = enabled,
                            role = Role.Checkbox,
                            onValueChange = { toggle() },
                        )
                    },
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(dimens.spacing.md),
        ) {
            if (!reviewing) {
                Checkbox(selected, onCheckedChange = null, enabled = enabled)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (visible) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.onSurface,
                        maxLines = if (expanded) Int.MAX_VALUE else 3,
                        overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                        onTextLayout = { if (!expanded) truncated = it.hasVisualOverflow },
                    )
                    val flags =
                        buildList {
                            add(row.target.profile)
                            if (effectiveRowPinned(row)) add("置顶")
                            if (effectiveRowArchived(row)) add("已归档")
                            when (effectiveRowUnread(row)) {
                                true -> add("未读")
                                false -> add("已读")
                                null -> add("已读状态未知")
                            }
                        }
                    Text(
                        flags.joinToString(" · "),
                        style = styles.messageMeta,
                        color = colors.onSurfaceVariant,
                    )

                    if (mustShowFullId || idExpanded || row.target.id.length <= 16) {
                        Text(
                            "对话编号 ${row.target.id}",
                            style = styles.messageMeta,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        HermesMiddleEllipsisText(
                            filename = "对话编号 ${row.target.id}",
                            maxDisplayWeight = 24f,
                            style = styles.messageMeta,
                            color = colors.onSurfaceVariant,
                        )
                    }

                    if (isPendingDelete) {
                        val scopeIds =
                            reviewed?.deletionScope() ?: row.target.keys
                                .map { it.rawSessionId() }
                                .toSet()
                        Text(
                            text = "删除范围：共 ${scopeIds.size} 条记录（含主会话）",
                            style = styles.messageMeta,
                            color = semantic.danger,
                        )
                    }
                }

                if (row.status.isNotBlank() || !visible) {
                    val denied = !visible && row.phase != BatchPhase.Deleted
                    Text(
                        if (denied) "对话已不可访问" else row.status,
                        style = styles.bannerBody,
                        color =
                            when {
                                denied -> semantic.danger
                                row.phase == BatchPhase.Rejected || row.phase == BatchPhase.Unconfirmed -> semantic.warning
                                row.phase == BatchPhase.Skipped -> colors.onSurfaceVariant
                                isPendingDelete -> semantic.danger
                                else -> colors.primary
                            },
                    )
                }
            }
        }

        val showActionStrip =
            (visible && (expanded || truncated || showCollapsedLongId || (!mustShowFullId && idExpanded) || canInspectObject)) ||
                (enabled && row.undo != null) ||
                onRetry != null
        if (showActionStrip) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
            ) {
                if (visible && (expanded || truncated)) {
                    HermesButton(
                        if (expanded) "收起标题" else "查看完整标题",
                        { expanded = !expanded },
                        style = HermesButtonStyle.Text,
                        maxLines = 2,
                    )
                }
                if (showCollapsedLongId) {
                    HermesButton(
                        "展开编号",
                        { idExpanded = true },
                        style = HermesButtonStyle.Text,
                        maxLines = 1,
                    )
                } else if (visible && !mustShowFullId && idExpanded) {
                    HermesButton(
                        "收起编号",
                        { idExpanded = false },
                        style = HermesButtonStyle.Text,
                        maxLines = 1,
                    )
                }
                if (canInspectObject) {
                    HermesButton(
                        "核对完整对象",
                        onInspect,
                        style = HermesButtonStyle.Text,
                        maxLines = 2,
                    )
                }
                if (enabled && row.undo != null) {
                    HermesButton("撤销此项", onUndo, style = HermesButtonStyle.Text, maxLines = 1)
                }
                if (onRetry != null) {
                    HermesButton("重试此项", onRetry, style = HermesButtonStyle.Tonal, maxLines = 1)
                }
            }
        }
    }
}
