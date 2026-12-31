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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import app.hermes.android.designsystem.HermesSemanticColors
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.ensureMinimumContrast
import app.hermes.android.designsystem.prefersDarkInk
import app.hermes.android.designsystem.tabular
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditApprovalPreview(
    p: Palette,
    edit: ApprovalEditPreview,
    allowFullscreen: Boolean = true,
    previewState: EditDiffPreviewState? = null,
) {
    val locale = LocalHermesLocale.current
    val zh = locale == HermesLocale.ZH_CN
    val resolvedState = if (previewState != null) previewState else rememberAsyncUnifiedDiffPreview(edit)
    var fullscreenOpen by remember(edit) { mutableStateOf(false) }

    val preview =
        when (resolvedState) {
            EditDiffPreviewState.Loading -> {
                SettingsProgress()
                return
            }
            is EditDiffPreviewState.Ready -> resolvedState.preview
        }

    if (!preview.safeToApprove) {
        SettingsNoticeCard(
            text = if (zh) "无法确认完整改动，只能拒绝" else "Cannot verify full changes; deny only",
            tone = HermesBadgeTone.Danger,
        )
        return
    }

    val headerPath = preview.displayPaths.firstOrNull() ?: if (zh) "未知文件" else "Unknown file"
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
            locale = locale,
            onOpenFullscreen = { fullscreenOpen = true },
        )
        UnifiedDiffViewport(
            p = p,
            preview = preview,
            lines = inlineLines,
            headerPath = headerPath,
            maxHeightDp = 260,
            locale = locale,
        )
        if (inlineTruncated) {
            Text(
                text =
                    if (zh) {
                        "仅显示前 ${inlineLines.size} 行，共 ${preview.totalLines} 行"
                    } else {
                        "Showing first ${inlineLines.size} of ${preview.totalLines} lines"
                    },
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
                    locale = locale,
                    onOpenFullscreen = {},
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    UnifiedDiffViewport(
                        p = p,
                        preview = preview,
                        lines = preview.lines,
                        headerPath = headerPath,
                        maxHeightDp = null,
                        locale = locale,
                    )
                }
                if (preview.truncated) {
                    Text(
                        text =
                            if (zh) {
                                "仅显示前 ${preview.lines.size} 行，共 ${preview.totalLines} 行"
                            } else {
                                "Showing first ${preview.lines.size} of ${preview.totalLines} lines"
                            },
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
    locale: HermesLocale = LocalHermesLocale.current,
    onOpenFullscreen: () -> Unit,
) {
    val zh = locale == HermesLocale.ZH_CN
    val headerPath = preview.displayPaths.joinToString(" · ").ifBlank { if (zh) "未知文件" else "Unknown file" }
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
            HermesTonalBadge(text = if (zh) "新建文件" else "New file", tone = HermesBadgeTone.Success, tabular = false)
        }
        if (preview.fileCount > 1) {
            HermesTonalBadge(
                text = if (zh) "${preview.fileCount} 个文件" else "${preview.fileCount} files",
                tone = HermesBadgeTone.Neutral,
                tabular = true,
            )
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
                    contentDescription = if (zh) "放大查看修改差异" else "Expand diff preview",
                    modifier = Modifier.size(18.dp),
                    tint = p.ink2,
                )
            }
        }
    }
}

@Immutable
internal data class EditDiffPalette(
    val baseBg: Color,
    val addedBg: Color,
    val removedBg: Color,
    val hunkBg: Color,
    val addedInk: Color,
    val removedInk: Color,
    val hunkInk: Color,
    val addedSymbolInk: Color,
    val removedSymbolInk: Color,
    val contextInk: Color,
)

internal fun resolveEditDiffPalette(
    p: Palette,
    semantic: HermesSemanticColors,
): EditDiffPalette {
    val baseBg = semantic.codeSyntax.container
    val codeInk = if (semantic.codeSyntax.plain != Color.Unspecified) semantic.codeSyntax.plain else p.ink
    val addedBg = semantic.successContainer.copy(alpha = 0.52f).compositeOver(baseBg)
    val removedBg = semantic.dangerContainer.copy(alpha = 0.52f).compositeOver(baseBg)
    val hunkBg = semantic.infoContainer.copy(alpha = 0.45f).compositeOver(baseBg)
    return EditDiffPalette(
        baseBg = baseBg,
        addedBg = addedBg,
        removedBg = removedBg,
        hunkBg = hunkBg,
        addedInk = ensureMinimumContrast(codeInk, addedBg, 4.5, preferLight = !prefersDarkInk(addedBg)),
        removedInk = ensureMinimumContrast(codeInk, removedBg, 4.5, preferLight = !prefersDarkInk(removedBg)),
        hunkInk = ensureMinimumContrast(semantic.onInfoContainer, hunkBg, 4.5, preferLight = !prefersDarkInk(hunkBg)),
        addedSymbolInk = ensureMinimumContrast(semantic.onSuccessContainer, addedBg, 4.5, preferLight = !prefersDarkInk(addedBg)),
        removedSymbolInk = ensureMinimumContrast(semantic.onDangerContainer, removedBg, 4.5, preferLight = !prefersDarkInk(removedBg)),
        contextInk = ensureMinimumContrast(p.ink2, baseBg, 4.5, preferLight = !prefersDarkInk(baseBg)),
    )
}

@Composable
private fun UnifiedDiffViewport(
    p: Palette,
    preview: UnifiedDiffPreview,
    lines: List<DiffLine>,
    headerPath: String,
    maxHeightDp: Int?,
    locale: HermesLocale = LocalHermesLocale.current,
) {
    val zh = locale == HermesLocale.ZH_CN
    val semantic = LocalHermesSemanticColors.current
    val shape = RoundedCornerShape(12.dp)
    val diffColors = remember(p, semantic) { resolveEditDiffPalette(p, semantic) }
    val baseBg = diffColors.baseBg
    val addedBg = diffColors.addedBg
    val removedBg = diffColors.removedBg
    val hunkBg = diffColors.hunkBg
    val addedInk = diffColors.addedInk
    val removedInk = diffColors.removedInk
    val hunkInk = diffColors.hunkInk
    val addedSymbolInk = diffColors.addedSymbolInk
    val removedSymbolInk = diffColors.removedSymbolInk
    val contextInk = diffColors.contextInk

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
                        if (zh) {
                            "文件修改预览，$headerPath，新增 ${preview.addedCount} 行，删除 ${preview.removedCount} 行"
                        } else {
                            "File edit preview, $headerPath, ${preview.addedCount} added, ${preview.removedCount} removed"
                        }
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
                        semanticPrefix = if (zh) "新增" else "Added"
                    }
                    DiffLineKind.Removed -> {
                        rowBg = removedBg
                        symbolInk = removedSymbolInk
                        textInk = removedInk
                        boldSymbol = true
                        semanticPrefix = if (zh) "删除" else "Removed"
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
                        symbolInk = contextInk
                        textInk = contextInk
                        boldSymbol = false
                        semanticPrefix = null
                    }
                    DiffLineKind.Context -> {
                        rowBg = Color.Transparent
                        symbolInk = contextInk
                        textInk = contextInk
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
                        modifier = Modifier.widthIn(min = 24.dp),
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
