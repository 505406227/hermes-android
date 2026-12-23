package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone

internal fun effectiveRowPinned(row: BatchRow): Boolean = row.snapshot?.pinned ?: row.target.pinned

internal fun effectiveRowArchived(row: BatchRow): Boolean = row.snapshot?.archived ?: row.target.archived

internal fun effectiveRowUnread(row: BatchRow): Boolean? = if (row.snapshot != null) row.snapshot.unread else row.target.unread

@Composable
internal fun SessionBatchMoreSheet(
    selectedRows: List<BatchRow>,
    keepPinned: Boolean,
    onToggleKeepPinned: (Boolean) -> Unit,
    onAction: (SessionBatchAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles

    val anyUnarchived = selectedRows.any { !effectiveRowArchived(it) }
    val anyArchived = selectedRows.any { effectiveRowArchived(it) }
    val anyUnpinned = selectedRows.any { !effectiveRowPinned(it) }
    val anyPinned = selectedRows.any { effectiveRowPinned(it) }
    val anyUnreadOrUnknown = selectedRows.any { effectiveRowUnread(it) != false }
    val anyReadOrUnknown = selectedRows.any { effectiveRowUnread(it) != true }

    val sheetShape = RoundedCornerShape(topStart = dimens.radii.sheet, topEnd = dimens.radii.sheet)

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(colors.scrim.copy(alpha = 0.34f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier =
                Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            shape = sheetShape,
            color = colors.surfaceContainerHigh,
            tonalElevation = dimens.elevation.sheet,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = dimens.spacing.lg, vertical = dimens.spacing.md),
                verticalArrangement = Arrangement.spacedBy(dimens.spacing.xs),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f).semantics { heading() },
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "更多操作",
                            style = styles.topBarTitle,
                            color = colors.onSurface,
                        )
                        Text(
                            text = "已选 ${selectedRows.size} 条对话",
                            style = styles.messageMeta,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    HermesIconTouchButton(
                        icon = HermesIcon.Close,
                        contentDescription = "关闭更多操作",
                        onClick = onDismiss,
                    )
                }

                HorizontalDivider(color = colors.outlineVariant)

                if (anyUnarchived) {
                    BatchSheetActionRow(
                        label = SessionBatchAction.ARCHIVE.label,
                        icon = HermesIcon.Archive,
                        onClick = {
                            onDismiss()
                            onAction(SessionBatchAction.ARCHIVE)
                        },
                    )
                }
                if (anyArchived) {
                    BatchSheetActionRow(
                        label = SessionBatchAction.UNARCHIVE.label,
                        icon = HermesIcon.Archive,
                        onClick = {
                            onDismiss()
                            onAction(SessionBatchAction.UNARCHIVE)
                        },
                    )
                }
                if (anyUnpinned) {
                    BatchSheetActionRow(
                        label = SessionBatchAction.PIN.label,
                        icon = HermesIcon.Pin,
                        onClick = {
                            onDismiss()
                            onAction(SessionBatchAction.PIN)
                        },
                    )
                }
                if (anyPinned) {
                    BatchSheetActionRow(
                        label = SessionBatchAction.UNPIN.label,
                        icon = HermesIcon.Pin,
                        onClick = {
                            onDismiss()
                            onAction(SessionBatchAction.UNPIN)
                        },
                    )
                }
                if (anyUnreadOrUnknown) {
                    BatchSheetActionRow(
                        label = SessionBatchAction.MARK_READ.label,
                        icon = HermesIcon.Check,
                        onClick = {
                            onDismiss()
                            onAction(SessionBatchAction.MARK_READ)
                        },
                    )
                }
                if (anyReadOrUnknown) {
                    BatchSheetActionRow(
                        label = SessionBatchAction.MARK_UNREAD.label,
                        icon = HermesIcon.Info,
                        onClick = {
                            onDismiss()
                            onAction(SessionBatchAction.MARK_UNREAD)
                        },
                    )
                }

                HorizontalDivider(color = colors.outlineVariant)

                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = dimens.sizes.minTouchTarget)
                            .clip(RoundedCornerShape(dimens.radii.md))
                            .toggleable(
                                value = keepPinned,
                                role = Role.Checkbox,
                                onValueChange = onToggleKeepPinned,
                            ).padding(horizontal = dimens.spacing.sm, vertical = dimens.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(dimens.spacing.md),
                ) {
                    HermesIconGlyph(
                        icon = HermesIcon.Shield,
                        contentDescription = null,
                        size = dimens.sizes.iconStandard,
                        tint = colors.primary,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "删除时保留置顶对话",
                            style = styles.rowTitle,
                            color = colors.onSurface,
                        )
                        Text(
                            text = if (keepPinned) "已开启保护，删除将跳过置顶项" else "已关闭保护，删除将包含置顶项",
                            style = styles.messageMeta,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Checkbox(checked = keepPinned, onCheckedChange = null)
                }

                BatchSheetActionRow(
                    label = "核对要删除的对话",
                    icon = HermesIcon.Trash,
                    tint = semantic.danger,
                    onClick = {
                        onDismiss()
                        onAction(SessionBatchAction.DELETE)
                    },
                )
            }
        }
    }
}

@Composable
private fun BatchSheetActionRow(
    label: String,
    icon: HermesIcon,
    tint: Color = HermesDesign.colors.onSurface,
    onClick: () -> Unit,
) {
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = dimens.sizes.minTouchTarget)
                .clip(RoundedCornerShape(dimens.radii.md))
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = dimens.spacing.sm, vertical = dimens.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dimens.spacing.md),
    ) {
        HermesIconGlyph(
            icon = icon,
            contentDescription = null,
            size = dimens.sizes.iconStandard,
            tint = tint,
        )
        Text(
            text = label,
            style = styles.rowTitle,
            color = tint,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun SessionBatchReviewBanners(
    action: SessionBatchAction,
    keepPinned: Boolean,
    busy: Boolean,
    reviewedRows: List<BatchRow>,
    preparedRows: List<BatchRow>,
    driftReason: String?,
    onToggleProtectAndReverify: () -> Unit,
    onReverify: () -> Unit,
    onRetryFailed: () -> Unit,
) {
    val dimens = HermesDesign.dimens
    val failedCount = reviewedRows.count { it.phase == BatchPhase.Rejected }
    val skippedPinnedCount = reviewedRows.count { it.phase == BatchPhase.Skipped }
    val pendingConversationCount =
        remember(preparedRows) {
            preparedRows.mapTo(mutableSetOf()) { it.target.profile to it.target.id }.size
        }
    val pendingRecordCount =
        remember(preparedRows) {
            preparedRows
                .flatMapTo(mutableSetOf()) { row ->
                    val scopeIds =
                        row.snapshot?.deletionScope()
                            ?: row.target.keys.mapTo(mutableSetOf()) { it.rawSessionId() }
                    scopeIds.map { sid -> row.target.profile to sid }
                }.size
        }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(dimens.spacing.sm),
    ) {
        if (action == SessionBatchAction.DELETE) {
            val protectionSummary =
                if (pendingConversationCount > 0) {
                    "将删除 $pendingConversationCount 个对话，共 $pendingRecordCount 条记录（含主会话），压缩历史和关联子会话将一并清除，其他设备也无法恢复。"
                } else {
                    "当前没有待确认删除的对话（共 0 条待删记录）。"
                }
            val deleteTone =
                when {
                    pendingConversationCount == 0 -> HermesStateTone.Neutral
                    keepPinned -> HermesStateTone.Warn
                    else -> HermesStateTone.Error
                }
            HermesStateBanner(
                title = if (keepPinned) "置顶保护已开启" else "包含置顶对话",
                subtitle = protectionSummary,
                badgeText = if (keepPinned) "保留置顶" else "含置顶",
                tone = deleteTone,
                icon = if (keepPinned) HermesIcon.Shield else HermesIcon.Trash,
                actions =
                    listOf(
                        HermesBannerAction(
                            label = if (keepPinned) "改为包含置顶" else "改为保留置顶",
                            enabled = !busy,
                            onClick = onToggleProtectAndReverify,
                        ),
                    ),
            )
            if (skippedPinnedCount > 0) {
                HermesStateBanner(
                    title = "已保留 $skippedPinnedCount 条置顶对话",
                    subtitle = "置顶对话已跳过，未计入本次删除范围。",
                    tone = HermesStateTone.Neutral,
                    icon = HermesIcon.Shield,
                )
            }
        } else {
            val hint =
                when {
                    action == SessionBatchAction.ARCHIVE -> "归档后可在已归档对话中找到。"
                    action.field == "unread" -> "只更改服务器上的已读标记，手机通知不会改变。"
                    else -> "仅修改本次核对通过的对话。"
                }
            HermesStateBanner(
                title = "核对 ${action.label}",
                subtitle = hint,
                tone = HermesStateTone.Neutral,
                icon = if (action == SessionBatchAction.ARCHIVE) HermesIcon.Archive else HermesIcon.Check,
            )
        }

        if (!driftReason.isNullOrBlank()) {
            HermesStateBanner(
                title = "权限或目标已变化",
                subtitle = driftReason,
                tone = HermesStateTone.Warn,
                icon = HermesIcon.Shield,
                actions =
                    listOf(
                        HermesBannerAction(
                            label = "重新核对",
                            emphasized = true,
                            enabled = !busy,
                            icon = HermesIcon.Refresh,
                            onClick = onReverify,
                        ),
                    ),
            )
        }

        if (failedCount > 0 && !busy) {
            HermesStateBanner(
                title = "$failedCount 项核对未完成",
                subtitle = "核对失败项未计入本次操作，可仅重试失败项。",
                tone = HermesStateTone.Warn,
                icon = HermesIcon.Refresh,
                actions =
                    listOf(
                        HermesBannerAction(
                            label = "仅重试失败项（$failedCount）",
                            emphasized = true,
                            icon = HermesIcon.Refresh,
                            onClick = onRetryFailed,
                        ),
                    ),
            )
        }
    }
}

@Composable
internal fun SessionBatchObjectInspectDialog(
    row: BatchRow,
    action: SessionBatchAction?,
    isDelete: Boolean,
    driftReason: String?,
    onDismiss: () -> Unit,
) {
    val colors = HermesDesign.colors
    val dimens = HermesDesign.dimens
    val styles = HermesDesign.textStyles
    val snapshot = row.snapshot
    val title = (snapshot?.title ?: row.target.title).ifBlank { "未命名对话" }
    val scopeIds =
        remember(row) {
            (
                snapshot?.deletionScope() ?: row.target.keys
                    .map { it.rawSessionId() }
                    .toSet()
            ).sorted()
        }
    val flags =
        buildList {
            add("Bot：${row.target.profile}")
            if (effectiveRowPinned(row)) add("置顶")
            if (effectiveRowArchived(row)) add("已归档")
            when (effectiveRowUnread(row)) {
                true -> add("未读")
                false -> add("已读")
                null -> add("已读状态待核实")
            }
        }
    val phaseSummary =
        when (row.phase) {
            BatchPhase.Reviewed -> action?.let { "待确认：${it.label}" } ?: "已核对"
            BatchPhase.Skipped -> "已保留置顶对话（不参与删除）"
            BatchPhase.Rejected -> "核对未完成：${row.status}"
            BatchPhase.Unconfirmed -> "结果待核实：${row.status}"
            BatchPhase.Unchanged -> "状态相同，无需修改"
            BatchPhase.Reading -> "正在核对"
            BatchPhase.Writing -> "正在写入"
            BatchPhase.Applied -> row.status
            BatchPhase.Deleted -> "已删除"
            BatchPhase.Ready -> "未核对"
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceContainerHigh,
        shape = RoundedCornerShape(dimens.radii.dialog),
        title = {
            Text(
                text = "核对完整对象",
                style = styles.topBarTitle,
                color = colors.onSurface,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(dimens.spacing.sm),
            ) {
                if (!driftReason.isNullOrBlank()) {
                    HermesStateBanner(
                        title = "权限或目标已变化",
                        subtitle = driftReason,
                        tone = HermesStateTone.Warn,
                        icon = HermesIcon.Shield,
                    )
                }
                InspectField(label = "完整标题", value = title)
                InspectField(label = "完整对话编号", value = row.target.id)
                InspectField(label = "状态与归属", value = flags.joinToString(" · "))
                if (action != null || row.status.isNotBlank()) {
                    InspectField(label = "当前核对状态", value = phaseSummary)
                }
                if (snapshot != null) {
                    InspectField(label = "核对版本", value = "revision ${snapshot.revision} · generation ${snapshot.generation}")
                }
                if ((isDelete && row.phase == BatchPhase.Reviewed) || scopeIds.size > 1) {
                    val scopeLabel =
                        if (isDelete && row.phase == BatchPhase.Reviewed) {
                            "关联记录范围（${scopeIds.size}）"
                        } else {
                            "关联记录（${scopeIds.size}）"
                        }
                    InspectField(
                        label = scopeLabel,
                        value = scopeIds.joinToString("\n"),
                    )
                }
            }
        },
        confirmButton = {
            HermesButton(
                text = "关闭",
                onClick = onDismiss,
                style = HermesButtonStyle.Tonal,
            )
        },
    )
}

@Composable
private fun InspectField(
    label: String,
    value: String,
) {
    val colors = HermesDesign.colors
    val styles = HermesDesign.textStyles
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = styles.messageMeta.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurfaceVariant,
        )
        Text(
            text = value,
            style = styles.bannerBody,
            color = colors.onSurface,
        )
    }
}
