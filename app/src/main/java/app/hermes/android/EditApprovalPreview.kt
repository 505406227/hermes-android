package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

@Immutable
internal sealed interface EditDiffPreviewState {
    data object Loading : EditDiffPreviewState

    data class Ready(
        val preview: UnifiedDiffPreview,
    ) : EditDiffPreviewState
}

/**
 * Builds a single bounded [UnifiedDiffPreview] off the Compose main thread on [Dispatchers.Default]
 * in a lifecycle-bound cancellable coroutine, shared by the approval gate, inline card, and fullscreen sheet.
 */
@Composable
internal fun rememberAsyncUnifiedDiffPreview(
    edit: ApprovalEditPreview,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): EditDiffPreviewState {
    val state by produceState<EditDiffPreviewState>(
        initialValue = EditDiffPreviewState.Loading,
        key1 = edit,
        key2 = dispatcher,
    ) {
        value = EditDiffPreviewState.Loading
        val built = buildUnifiedDiffPreviewAsync(edit, DIFF_FULLSCREEN_MAX_LINES, dispatcher)
        value = EditDiffPreviewState.Ready(built)
    }
    return state
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun EditApprovalPreview(
    p: Palette,
    edit: ApprovalEditPreview,
    allowFullscreen: Boolean = true,
    previewState: EditDiffPreviewState? = null,
) {
    val resolvedState = if (previewState != null) previewState else rememberAsyncUnifiedDiffPreview(edit)
    var fullscreenOpen by remember(edit) { mutableStateOf(false) }

    val preview =
        when (resolvedState) {
            EditDiffPreviewState.Loading -> {
                val shape = RoundedCornerShape(12.dp)
                val reducedMotion = rememberReducedMotion()
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(p.chip, shape)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (reducedMotion) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(p.ink2))
                    } else {
                        LoadingIndicator(modifier = Modifier.size(16.dp), color = p.ink2)
                    }
                    Text(
                        text = "正在解析修改预览…",
                        color = p.ink2,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                return
            }
            is EditDiffPreviewState.Ready -> resolvedState.preview
        }

    if (!preview.safeToApprove) {
        SettingsNoticeCard(
            text = preview.unsafeReason ?: "无法辨清修改范围，仅允许拒绝",
            tone = HermesBadgeTone.Danger,
        )
        return
    }

    val headerPath = preview.displayPaths.firstOrNull() ?: "未知文件"
    val inlineLines =
        remember(preview) {
            if (preview.lines.size > DIFF_DEFAULT_MAX_LINES) {
                preview.lines.take(DIFF_DEFAULT_MAX_LINES)
            } else {
                preview.lines
            }
        }
    val inlineTruncated = preview.truncated || preview.totalLines > inlineLines.size

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        EditDiffHeaderBar(
            p = p,
            preview = preview,
            showFullscreenButton = allowFullscreen,
            onOpenFullscreen = { fullscreenOpen = true },
        )
        UnifiedDiffViewport(
            p = p,
            preview = preview,
            lines = inlineLines,
            headerPath = headerPath,
            maxHeightDp = 260,
        )
        if (inlineTruncated) {
            Text(
                text = "改动较长，已展示前 ${inlineLines.size} 行（共 ${preview.totalLines} 行），可点右上角放大查看",
                color = p.ink2,
                style = MaterialTheme.typography.labelSmall.tabular(),
            )
        }
    }

    if (fullscreenOpen && allowFullscreen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { fullscreenOpen = false },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            dragHandle = { BottomSheetDefaults.DragHandle() },
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.85f)
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                EditDiffHeaderBar(
                    p = p,
                    preview = preview,
                    showFullscreenButton = false,
                    onOpenFullscreen = {},
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    UnifiedDiffViewport(
                        p = p,
                        preview = preview,
                        lines = preview.lines,
                        headerPath = headerPath,
                        maxHeightDp = null,
                    )
                }
                if (preview.truncated) {
                    Text(
                        text = "文件差异超过 ${preview.lines.size} 行安全预览上限（共 ${preview.totalLines} 行）",
                        color = p.ink2,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                    )
                }
            }
        }
    }
}

@Composable
private fun EditDiffHeaderBar(
    p: Palette,
    preview: UnifiedDiffPreview,
    showFullscreenButton: Boolean,
    onOpenFullscreen: () -> Unit,
) {
    val headerPath = preview.displayPaths.joinToString(" · ").ifBlank { "未知文件" }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = headerPath,
            color = p.ink,
            style = HermesCodeTextStyle,
            maxLines = 1,
            softWrap = false,
            modifier =
                Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
        )
        if (preview.isNewFile) {
            HermesTonalBadge(text = "新建文件", tone = HermesBadgeTone.Success, tabular = false)
        }
        if (preview.fileCount > 1) {
            HermesTonalBadge(text = "${preview.fileCount} 个文件", tone = HermesBadgeTone.Neutral, tabular = true)
        }
        if (preview.addedCount > 0) {
            HermesTonalBadge(text = "+${preview.addedCount}", tone = HermesBadgeTone.Success, tabular = true)
        }
        if (preview.removedCount > 0) {
            HermesTonalBadge(text = "-${preview.removedCount}", tone = HermesBadgeTone.Danger, tabular = true)
        }
        if (showFullscreenButton) {
            IconButton(
                onClick = onOpenFullscreen,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_fullscreen),
                    contentDescription = "放大查看修改差异",
                    modifier = Modifier.size(18.dp),
                    tint = p.ink2,
                )
            }
        }
    }
}

@Composable
private fun UnifiedDiffViewport(
    p: Palette,
    preview: UnifiedDiffPreview,
    lines: List<DiffLine>,
    headerPath: String,
    maxHeightDp: Int?,
) {
    val semantic = LocalHermesSemanticColors.current
    val shape = RoundedCornerShape(12.dp)
    val baseBg = p.chip
    val addedOverlay = semantic.successContainer.copy(alpha = 0.52f)
    val removedOverlay = semantic.dangerContainer.copy(alpha = 0.52f)
    val hunkOverlay = semantic.waitingContainer.copy(alpha = 0.45f)
    val addedBg = remember(addedOverlay, baseBg) { addedOverlay.compositeOver(baseBg) }
    val removedBg = remember(removedOverlay, baseBg) { removedOverlay.compositeOver(baseBg) }
    val hunkBg = remember(hunkOverlay, baseBg) { hunkOverlay.compositeOver(baseBg) }
    val addedInk = remember(p.ink, addedBg) { ensureMinimumContrast(p.ink, addedBg, 4.5) }
    val removedInk = remember(p.ink, removedBg) { ensureMinimumContrast(p.ink, removedBg, 4.5) }
    val hunkInk = remember(semantic.onWaitingContainer, hunkBg) { ensureMinimumContrast(semantic.onWaitingContainer, hunkBg, 4.5) }
    val addedSymbolInk =
        remember(semantic.onSuccessContainer, addedBg) {
            ensureMinimumContrast(semantic.onSuccessContainer, addedBg, 4.5)
        }
    val removedSymbolInk =
        remember(semantic.onDangerContainer, removedBg) {
            ensureMinimumContrast(semantic.onDangerContainer, removedBg, 4.5)
        }

    val heightMod = if (maxHeightDp != null) Modifier.heightIn(max = maxHeightDp.dp) else Modifier.fillMaxHeight()
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(heightMod)
                .clip(shape)
                .background(baseBg, shape)
                .semantics {
                    contentDescription =
                        "文件修改预览，$headerPath，新增 ${preview.addedCount} 行，删除 ${preview.removedCount} 行"
                }.verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState())
                .padding(vertical = 6.dp),
    ) {
        Column(modifier = Modifier.width(IntrinsicSize.Max)) {
            lines.forEach { line ->
                val rowBg: Color
                val symbolInk: Color
                val textInk: Color
                val boldSymbol: Boolean
                val semanticPrefix: String?
                when (line.kind) {
                    DiffLineKind.Added -> {
                        rowBg = addedBg
                        symbolInk = addedSymbolInk
                        textInk = addedInk
                        boldSymbol = true
                        semanticPrefix = "新增"
                    }
                    DiffLineKind.Removed -> {
                        rowBg = removedBg
                        symbolInk = removedSymbolInk
                        textInk = removedInk
                        boldSymbol = true
                        semanticPrefix = "删除"
                    }
                    DiffLineKind.Hunk, DiffLineKind.FileHeader -> {
                        rowBg = hunkBg
                        symbolInk = hunkInk
                        textInk = hunkInk
                        boldSymbol = true
                        semanticPrefix = null
                    }
                    DiffLineKind.Omitted -> {
                        rowBg = Color.Transparent
                        symbolInk = p.ink2
                        textInk = p.ink2
                        boldSymbol = false
                        semanticPrefix = null
                    }
                    DiffLineKind.Context -> {
                        rowBg = Color.Transparent
                        symbolInk = p.ink2
                        textInk = p.ink2
                        boldSymbol = false
                        semanticPrefix = null
                    }
                }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(rowBg)
                            .padding(end = 10.dp, top = 1.dp, bottom = 1.dp)
                            .then(
                                if (semanticPrefix != null) {
                                    Modifier.semantics { contentDescription = "$semanticPrefix ${line.text}" }
                                } else {
                                    Modifier
                                },
                            ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = line.symbol,
                        color = symbolInk,
                        style = HermesCodeTextStyle,
                        fontWeight = if (boldSymbol) FontWeight.Bold else FontWeight.Normal,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.width(24.dp),
                        softWrap = false,
                    )
                    Text(
                        text = line.text,
                        color = textInk,
                        style = if (line.kind == DiffLineKind.Omitted) MaterialTheme.typography.labelSmall else HermesCodeTextStyle,
                        softWrap = false,
                        maxLines = 1,
                        overflow = TextOverflow.Visible,
                    )
                }
            }
        }
    }
}
