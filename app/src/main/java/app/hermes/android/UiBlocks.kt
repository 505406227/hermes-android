package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.hermesEnter
import app.hermes.android.designsystem.rememberHermesMotionArmed
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.delay
import java.util.Locale

// ============================================================================
// 流式执行块与审批卡：全部无状态，状态从参数读，变更通过回调抛给数据层。
// 颜色全部由主题与 LocalHermesSemanticColors / LocalActionAccent 驱动。
// ============================================================================

/** 工具耗时：毫秒 → 0.8s / 820ms */
private fun msLabel(ms: Long): String = if (ms >= 1000L) String.format(Locale.US, "%.1fs", ms / 1000.0) else "${ms}ms"

/** 小标题（目标/摘要/输出末尾…） */
@Composable
private fun DetailLabel(
    p: Palette,
    text: String,
) {
    Text(
        text = text,
        color = p.ink2.copy(alpha = 0.82f),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
    )
}

/** 等宽代码/预览块，超高可滚 */
@Composable
private fun CodeBox(
    p: Palette,
    text: String,
    maxHeightDp: Int,
    muted: Boolean = false,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(max = maxHeightDp.dp)
            .clip(shape)
            .background(p.chip, shape)
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
    ) {
        Text(
            text = text,
            color = if (muted) p.ink2 else p.ink,
            style = HermesCodeTextStyle,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RunningDotOrIndicator(p: Palette) {
    if (rememberReducedMotion()) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(p.accent))
    } else {
        LoadingIndicator(
            modifier = Modifier.size(18.dp),
            color = p.accent,
        )
    }
}

// ============================================================================
// 2) 子代理块（保留签名兼容既有测试；主聊天流已收敛至 SubagentBottomRoundSection）
// ============================================================================

internal enum class SubState(
    val label: String,
) {
    QUEUED("排队中"),
    RUNNING("运行中"),
    DONE("已完成"),
    FAILED("失败"),
    INTERRUPTED("已中断"),
    UNCONFIRMED("状态待确认"),
}

internal fun subStateOf(part: Part.Subagent): SubState = subStateOf(part.status)

internal fun subStateOf(status: String): SubState =
    when (status.trim().lowercase()) {
        "queued", "pending", "排队中" -> SubState.QUEUED
        "running", "active", "运行中" -> SubState.RUNNING
        "complete", "completed", "done", "success", "succeeded", "finished", "完成", "已完成" -> SubState.DONE
        "fail", "failed", "error", "timeout", "timed_out", "失败" -> SubState.FAILED
        "interrupted", "cancelled", "canceled", "stopped", "中断", "已中断", "已停" -> SubState.INTERRUPTED
        else -> SubState.UNCONFIRMED
    }

// ============================================================================
// 3) 工具块：AppIconName.Tool + 工具名 + 状态胶囊 + 耗时；展开看参数与结果
// ============================================================================

internal fun toolIsFailed(part: Part.Tool): Boolean {
    val s = part.status.lowercase()
    return part.failed || s.contains("fail") || s.contains("error") || s.contains("失败")
}

internal fun toolIsRunning(part: Part.Tool): Boolean {
    if (toolIsFailed(part)) return false
    val s = part.status.lowercase()
    val terminal =
        s.contains("complete") ||
            s.contains("done") ||
            s.contains("success") ||
            s.contains("finish") ||
            s.contains("完成") ||
            part.durationMs > 0L
    return !terminal
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ToolBlock(
    p: Palette,
    part: Part.Tool,
    truncated: Boolean = false,
    truncatedSizeHint: String? = null,
    fullOutputText: String? = null,
    fullOutputLoading: Boolean = false,
    fullOutputError: String? = null,
    fullOutputTooLarge: Boolean = false,
    onLoadFullOutput: (() -> Unit)? = null,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val semantic = LocalHermesSemanticColors.current
    val actionAccent = LocalActionAccent.current
    val typography = MaterialTheme.typography
    val display = LocalTranscriptDisplay.current
    val holdReading = LocalHoldReadingPosition.current
    val armed = rememberHermesMotionArmed()
    val open = display.expanded(part)
    val failed = toolIsFailed(part)
    val running = toolIsRunning(part)
    val mcp = remember(part.name, part.preview) { part.mcpLabel() }
    val link = part.name == LinkReaderTool
    val action = part.action()
    val toolName = mcp ?: action.label
    val sourceHost = remember(link, part.preview) { if (link) linkHost(part.preview) else null }
    val reading =
        remember(link, part.result, fullOutputText, failed, open) {
            if (link && (open || failed)) readingResult(fullOutputText ?: part.result, failed) else null
        }
    // The display preference may expand hundreds of rows. Fetch a saved output only on request.
    var fullOutputSheetOpen by remember(part.outputKey) { mutableStateOf(false) }
    var copiedFlash by remember(part.outputKey) { mutableIntStateOf(0) }
    LaunchedEffect(copiedFlash) {
        if (copiedFlash > 0) {
            delay(700L)
            copiedFlash = 0
        }
    }
    val toolTint =
        when {
            failed -> semantic.danger
            running -> p.accent
            else -> semantic.success
        }
    val stateText =
        when {
            running -> "运行中"
            failed -> "失败"
            else -> "完成"
        }
    val target = LocalToolLocations.current.resolve(part.target())
    val targetText = target?.displayLabel()?.let { "，$it" }.orEmpty()
    val actionText = if (open) "收起" else "展开"
    // Expanded details retain the command, error, and result. Never put raw wire data in a one-line preview.
    val summary =
        if (!open && link && display.mode == TranscriptDisplayMode.Partial) {
            reading ?: sourceHost.orEmpty()
        } else {
            ""
        }
    val containerShape = RoundedCornerShape(16.dp)

    Column(
        Modifier
            .fillMaxWidth()
            .clip(containerShape)
            .background(p.surface, containerShape),
    ) {
        TranscriptToggleRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics { contentDescription = "工具 $toolName$targetText，$stateText，$actionText" }
                .clickable(role = Role.Button, onClickLabel = actionText) {
                    holdReading()
                    onToggle()
                }.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            AppIcon(name = action.icon, size = 16.dp, tint = toolTint)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                ToolLabels {
                    Text(
                        text = toolName,
                        color = p.ink,
                        style = typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    DeviceBadge(p, target)
                }
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        color = if (failed) semantic.danger else p.ink2,
                        style = typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            if (running) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesTonalBadge(text = "运行中", tone = HermesBadgeTone.Primary, tabular = false)
                    RunningDotOrIndicator(p)
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesTonalBadge(
                        text = if (failed) "失败" else "完成",
                        tone = if (failed) HermesBadgeTone.Danger else HermesBadgeTone.Success,
                        tabular = false,
                    )
                    if (part.durationMs > 0L) {
                        Text(
                            text = msLabel(part.durationMs),
                            color = p.ink2,
                            style = typography.labelSmall.tabular(),
                            maxLines = 1,
                        )
                    }
                }
            }
            Spacer(Modifier.width(4.dp))
            AppIcon(
                name = AppIconName.ChevronRight,
                size = 16.dp,
                tint = p.ink2,
                modifier = Modifier.hermesChevron(open),
            )
        }

        if (open) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesEnter(armed, HermesMotionTokens.Durations.RevealMs, HermesMotionTokens.Displacements.RevealRise)
                    .padding(start = 14.dp, end = 12.dp, top = 2.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (mcp != null) {
                    DetailLabel(p, "工具名称")
                    Text(part.name, color = p.ink2, style = typography.bodySmall)
                }
                if (sourceHost != null) {
                    Text(sourceHost, color = p.ink2, style = typography.labelSmall)
                } else if (!link && part.preview.isNotBlank()) {
                    DetailLabel(p, "参数")
                    CodeBox(p, part.preview, maxHeightDp = 120, muted = true)
                }
                if (running && part.progress.isNotBlank()) {
                    DetailLabel(p, "进度")
                    Text(part.progress, color = p.ink2, style = typography.bodySmall)
                }
                val activeOutput = fullOutputText ?: part.result
                val expandedFull = fullOutputText != null
                if (link) {
                    if (reading != null) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(
                                text = reading,
                                color = if (failed) semantic.danger else p.ink,
                                style = typography.bodySmall,
                                modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                    if (expandedFull && reading == null) {
                        Text("没有可显示的正文。", color = p.ink2, style = typography.bodySmall)
                    }
                } else if (activeOutput.isNotBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DetailLabel(p, "结果")
                        Spacer(Modifier.weight(1f))
                        if (expandedFull) {
                            HermesIconButton(
                                icon = AppIconName.Copy,
                                contentDescription = "复制完整工具输出",
                                compact = true,
                                tint = if (copiedFlash > 0) actionAccent else Color.Unspecified,
                                onClick = {
                                    try {
                                        val cb = context.getSystemService(ClipboardManager::class.java)
                                        checkNotNull(cb).setPrimaryClip(ClipData.newPlainText("工具输出", activeOutput))
                                        copiedFlash++
                                    } catch (_: RuntimeException) {
                                        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                            HermesButton(
                                text = "展开看",
                                style = HermesButtonStyle.Text,
                                onClick = { fullOutputSheetOpen = true },
                            )
                        }
                    }
                    val resultShape = RoundedCornerShape(12.dp)
                    val showFadeMask = truncated && !expandedFull
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = if (expandedFull) 320.dp else 160.dp)
                            .clip(resultShape)
                            .background(p.chip, resultShape)
                            .drawWithContent {
                                drawContent()
                                if (showFadeMask) {
                                    val fadeHeight = 24.dp.toPx().coerceAtMost(size.height)
                                    drawRect(
                                        brush =
                                            Brush.verticalGradient(
                                                colors = listOf(Color.Transparent, p.chip),
                                                startY = size.height - fadeHeight,
                                                endY = size.height,
                                            ),
                                        topLeft = Offset(0f, size.height - fadeHeight),
                                        size = Size(size.width, fadeHeight),
                                    )
                                }
                            }.verticalScroll(rememberScrollState())
                            .then(if (expandedFull) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                            .padding(10.dp),
                    ) {
                        Text(
                            text = activeOutput,
                            color =
                                when {
                                    failed -> semantic.danger
                                    expandedFull -> p.ink
                                    else -> p.ink2
                                },
                            style = if (expandedFull) HermesCodeTextStyle else typography.bodySmall,
                            softWrap = !expandedFull,
                        )
                    }
                }
                if (truncated && !expandedFull && onLoadFullOutput != null) {
                    if (fullOutputTooLarge) {
                        Text("输出过长，仅显示开头。", color = p.ink2, style = typography.labelSmall)
                    } else if (part.serverMessageId == null) {
                        Text("等待工具记录保存。", color = p.ink2, style = typography.labelSmall)
                    } else {
                        if (!fullOutputError.isNullOrBlank()) {
                            Text(fullOutputError, color = semantic.danger, style = typography.bodySmall)
                        }
                        HermesButton(
                            text =
                                when {
                                    fullOutputLoading -> "正在读取…"
                                    !fullOutputError.isNullOrBlank() -> "重新读取"
                                    link -> "读取已保存的正文"
                                    !truncatedSizeHint.isNullOrBlank() -> "查看全部 · $truncatedSizeHint"
                                    else -> "查看全部"
                                },
                            style = HermesButtonStyle.Tonal,
                            enabled = !fullOutputLoading,
                            onClick = {
                                holdReading()
                                onLoadFullOutput()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    if (fullOutputSheetOpen && fullOutputText != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { fullOutputSheetOpen = false },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            dragHandle = { HermesBottomSheetHandle() },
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
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "$toolName · 完整输出",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    HermesIconButton(
                        icon = AppIconName.Copy,
                        contentDescription = "复制完整输出",
                        compact = true,
                        tint = if (copiedFlash > 0) actionAccent else Color.Unspecified,
                        onClick = {
                            try {
                                val cb = context.getSystemService(ClipboardManager::class.java)
                                checkNotNull(cb).setPrimaryClip(ClipData.newPlainText("工具输出", fullOutputText))
                                copiedFlash++
                            } catch (_: RuntimeException) {
                                Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(p.chip)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                ) {
                    Text(
                        text = fullOutputText,
                        color = if (failed) semantic.danger else p.ink,
                        style = HermesCodeTextStyle,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

// ============================================================================
// 4) 旁白：message.interim，浅灰小字，段前无图标
// ============================================================================

@Composable
fun InterimBlock(
    p: Palette,
    text: String,
) {
    Text(
        text = text,
        color = p.ink2.copy(alpha = 0.82f),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
    )
}

// ============================================================================
// 5) 会话内无标题审批卡（design_system.md §7.3）：
//    - 无标题、16dp 圆角、警告色描边
//    - 正文 + 可选服务端灰字简述 + 嵌入式 EditApprovalPreview Diff
//    - 等宽「拒绝」（Tonal）+「允许一次」（Primary），配轻震动
//    - 处理后原位缩成居中细分隔线文字（「已允许一次」/「已拒绝」）
// ============================================================================

internal fun formatResolvedApprovalDividerText(resolved: String): String =
    when (resolved.trim().lowercase()) {
        "once" -> "已允许一次"
        "deny" -> "已拒绝"
        "session" -> "本会话已允许"
        "always" -> "已始终允许"
        "invalid" -> "审批已失效"
        else -> if (resolved.startsWith("已")) resolved else "已处理"
    }

internal fun formatApprovalSandboxBadges(part: Part.Approval): List<Pair<String, HermesBadgeTone>> =
    buildList {
        part.toolName?.takeIf(String::isNotBlank)?.let { add("工具 $it" to HermesBadgeTone.Secondary) }
        part.kind?.takeIf(String::isNotBlank)?.let { kind ->
            val label =
                when (kind.lowercase()) {
                    "access" -> "目录访问"
                    "network" -> "网络访问"
                    "command" -> "命令执行"
                    else -> kind
                }
            add(label to HermesBadgeTone.Neutral)
        }
        part.access?.takeIf(String::isNotBlank)?.let { access ->
            val label =
                when (access.lowercase()) {
                    "read" -> "只读"
                    "read_write" -> "读写"
                    else -> access
                }
            val tone = if (access.equals("read_write", ignoreCase = true)) HermesBadgeTone.Warning else HermesBadgeTone.Secondary
            add("权限 $label" to tone)
        }
        part.risk?.takeIf(String::isNotBlank)?.let { risk ->
            val lower = risk.lowercase()
            val tone =
                when {
                    "high" in lower || "critical" in lower || "高" in risk -> HermesBadgeTone.Danger
                    "medium" in lower || "warn" in lower || "中" in risk -> HermesBadgeTone.Warning
                    else -> HermesBadgeTone.Neutral
                }
            add("风险 $risk" to tone)
        }
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
fun ApprovalCard(
    p: Palette,
    part: Part.Approval,
    busy: Boolean,
    available: Boolean = true,
    blocked: Boolean = false,
    feedback: String? = null,
    compact: Boolean = false,
    allowSession: Boolean = false,
    allowPermanent: Boolean = part.allowPermanent,
    onSubmitWithReason: ((choice: String, reason: String?) -> Unit)? = null,
    onSubmit: (choice: String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val haptic = LocalHapticFeedback.current
    val resolved = part.resolved

    // 已处理：原位缩成一条居中细分隔线文字（不弹 Toast）
    if (resolved != null) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = scheme.outlineVariant.copy(alpha = 0.65f),
            )
            Text(
                text = formatResolvedApprovalDividerText(resolved),
                color = scheme.onSurfaceVariant,
                fontSize = 11.sp,
                lineHeight = 14.sp,
            )
            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = scheme.outlineVariant.copy(alpha = 0.65f),
            )
        }
        return
    }

    val editPreviewState =
        if (part.edit != null) {
            rememberAsyncUnifiedDiffPreview(part.edit)
        } else {
            null
        }
    val editDiffUnsafe =
        part.edit != null &&
            (editPreviewState !is EditDiffPreviewState.Ready || !editPreviewState.preview.safeToApprove)
    val editBlocked = part.editUnavailable || editDiffUnsafe
    val hasOnce = !editBlocked && "once" in part.choices
    val hasDeny = "deny" in part.choices
    val hasAlways =
        allowPermanent &&
            part.allowPermanent &&
            !editBlocked &&
            part.edit == null &&
            "always" in part.choices
    val enabled = available && !busy && !blocked
    val cardShape = RoundedCornerShape(16.dp)
    var showReasonInput by remember(part) { mutableStateOf(false) }
    var denialReason by remember(part) { mutableStateOf("") }
    val denialIssue = remember(denialReason) { denialReason.trim().denialReasonIssue() }
    val sandboxBadges = remember(part) { formatApprovalSandboxBadges(part) }
    val locations = LocalToolLocations.current
    val target = part.toolName?.let { locations.resolve(ToolTarget("", it, part.device)) }

    fun submitDecision(
        choice: String,
        reason: String? = null,
    ) {
        val cleanReason = if (choice == "deny") reason.checkedDenialReason() else null
        if (onSubmitWithReason != null) {
            onSubmitWithReason(choice, cleanReason)
        } else {
            onSubmit(choice)
        }
    }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(scheme.surfaceContainerLow, cardShape)
                .border(1.5.dp, semantic.warning, cardShape)
                .padding(if (compact) 12.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        if (sandboxBadges.isNotEmpty() || !part.path.isNullOrBlank() || !part.host.isNullOrBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (sandboxBadges.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        DeviceBadge(p, target)
                        sandboxBadges.forEach { (label, tone) ->
                            HermesTonalBadge(text = label, tone = tone, tabular = false)
                        }
                    }
                }
                part.path?.takeIf(String::isNotBlank)?.let { path ->
                    Text(
                        text = "路径：$path",
                        color = scheme.onSurface,
                        style = HermesCodeTextStyle,
                    )
                }
                part.host?.takeIf(String::isNotBlank)?.let { host ->
                    Text(
                        text = "目标主机：$host",
                        color = scheme.onSurface,
                        style = HermesCodeTextStyle,
                    )
                }
            }
        }
        // 第 1 层：正文（无标题！）或嵌入式文件修改 Diff 预览
        when {
            part.edit != null -> {
                EditApprovalPreview(p, part.edit, previewState = editPreviewState)
            }
            part.editUnavailable -> {
                Text(
                    text = "修改内容显示不全",
                    color = semantic.danger,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            }
            part.command.isNotBlank() -> {
                val cmdShape = RoundedCornerShape(12.dp)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 116.dp)
                        .clip(cmdShape)
                        .background(scheme.surfaceContainerHigh, cmdShape)
                        .verticalScroll(rememberScrollState())
                        .padding(if (compact) 8.dp else 10.dp),
                ) {
                    Text(
                        text = part.command,
                        color = scheme.onSurface,
                        style = HermesCodeTextStyle,
                    )
                }
            }
        }

        // 第 2 层：可选服务端灰字简述（无简述不占位）
        val summaryText =
            when {
                part.edit != null -> part.safeSummary()
                part.editUnavailable -> ""
                else -> part.description
            }
        if (summaryText.isNotBlank()) {
            Text(
                text = summaryText,
                color = scheme.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
        }

        val statusNote =
            when {
                busy -> "提交中…"
                !feedback.isNullOrBlank() -> feedback
                !available -> "暂时无法提交。请核对原会话和连接。"
                blocked -> "请先核对上一项操作。"
                else -> null
            }
        if (statusNote != null) {
            Text(
                text = statusNote,
                color = semantic.warning,
                fontSize = 11.sp,
                lineHeight = 15.sp,
            )
        }

        if (hasDeny && enabled && onSubmitWithReason != null) {
            if (showReasonInput) {
                DenialReasonInput(denialReason, denialIssue) { denialReason = it }
            } else {
                TextButton(
                    onClick = { showReasonInput = true },
                    modifier = Modifier.align(Alignment.Start),
                ) {
                    Text("附带拒绝原因…", fontSize = 12.sp)
                }
            }
        }

        // 第 3 层：等宽「拒绝」（次按钮）+「允许一次」（主按钮）
        if (hasDeny || hasOnce) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasDeny) {
                    HermesButton(
                        text = "拒绝",
                        style = HermesButtonStyle.Tonal,
                        enabled = enabled && denialIssue == null,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            submitDecision("deny", denialReason)
                        },
                        modifier = Modifier.weight(1f),
                        maxLines = Int.MAX_VALUE,
                    )
                }
                if (hasOnce) {
                    HermesButton(
                        text = "允许一次",
                        style = HermesButtonStyle.Primary,
                        enabled = enabled,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            submitDecision("once")
                        },
                        modifier = Modifier.weight(1f),
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
        }
        if ((allowSession || hasAlways) && enabled) {
            var confirmingSession by remember(part) { mutableStateOf(false) }
            var confirmingAlways by remember(part) { mutableStateOf(false) }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (allowSession) {
                    TextButton(onClick = { confirmingSession = true }) {
                        Text("本会话允许同类操作…")
                    }
                }
                if (hasAlways) {
                    TextButton(onClick = { confirmingAlways = true }) {
                        Text("始终允许…", color = semantic.danger)
                    }
                }
            }
            if (confirmingSession) {
                AlertDialog(
                    onDismissRequest = { confirmingSession = false },
                    title = { Text("本会话允许同类操作？") },
                    text = {
                        Text(
                            "允许后，Hermes 在本会话中执行同类操作时将不再询问。设备操作按动作和前台或后台执行方式区分，可能涉及本会话中的其他设备。",
                        )
                    },
                    dismissButton = { TextButton(onClick = { confirmingSession = false }) { Text("取消") } },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmingSession = false
                            submitDecision("session")
                        }) { Text("本会话允许") }
                    },
                )
            }
            if (confirmingAlways) {
                val targetDetail =
                    listOfNotNull(
                        part.toolName?.takeIf(String::isNotBlank)?.let { "工具：$it" },
                        part.path?.takeIf(String::isNotBlank)?.let { "路径：$it" },
                        part.host?.takeIf(String::isNotBlank)?.let { "主机：$it" },
                        part.risk?.takeIf(String::isNotBlank)?.let { "风险：$it" },
                        part.command
                            .takeIf(String::isNotBlank)
                            ?.take(120)
                            ?.let { "操作：$it" },
                    ).joinToString("\n")
                AlertDialog(
                    onDismissRequest = { confirmingAlways = false },
                    title = { Text("高风险：永久允许此规则？") },
                    text = {
                        Text(
                            buildString {
                                append("确认后将保存永久规则，Hermes 在后续所有会话中执行同类操作都将不再逐次询问，直到你在审批设置中手动撤销。")
                                if (targetDetail.isNotBlank()) {
                                    append("\n\n")
                                    append(targetDetail)
                                }
                            },
                        )
                    },
                    dismissButton = { TextButton(onClick = { confirmingAlways = false }) { Text("取消") } },
                    confirmButton = {
                        TextButton(onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            confirmingAlways = false
                            submitDecision("always")
                        }) { Text("确认始终允许", color = semantic.danger) }
                    },
                )
            }
        }
    }
}

// ============================================================================
// 6) 错误块 + 语义重发按钮
// ============================================================================

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ErrorRetryRow(
    p: Palette,
    text: String,
    onRetry: () -> Unit,
    actionLabel: String = "重发",
) {
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(semantic.dangerContainer, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(text, color = semantic.onDangerContainer, style = typography.bodySmall)
        HermesButton(
            text = actionLabel,
            style = HermesButtonStyle.Danger,
            onClick = onRetry,
        )
    }
}
