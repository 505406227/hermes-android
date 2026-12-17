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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

// ============================================================================
// 流式执行块与审批卡：全部无状态，状态从参数读，变更通过回调抛给数据层。
// 颜色全部由主题与 LocalHermesSemanticColors / LocalActionAccent 驱动。
// ============================================================================

/** m:ss，用于“已跑 3:20” */
private fun fmtClock(totalSec: Long): String {
    val s = totalSec.coerceAtLeast(0L)
    val m = s / 60L
    val r = s % 60L
    return if (m > 0L) {
        String.format(Locale.US, "%d:%02d", m, r)
    } else {
        String.format(Locale.US, "0:%02d", r)
    }
}

/** 取首句并截断；用于子代理预览行的状态后缀 */
private fun firstClause(
    raw: String,
    max: Int,
): String {
    val t = raw.trim().replace("\r", "")
    if (t.isEmpty()) return ""
    var cut = -1
    for (i in t.indices) {
        val c = t[i]
        if (c == '.' || c == '。' || c == '!' || c == '！' || c == '?' || c == '？' || c == '\n') {
            cut = i
            break
        }
    }
    val s = if (cut > 0) t.substring(0, cut).trim() else t
    return if (s.length > max) s.take(max) + "…" else s
}

/** 单行截断（不补省略号，交给 Text 的 ellipsis 处理） */
private fun clip(
    raw: String,
    max: Int,
): String {
    val t = raw.trim().replace("\n", " ")
    return if (t.length > max) t.take(max) else t
}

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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SubagentBlock(
    p: Palette,
    part: Part.Subagent,
    nowMs: Long,
    onToggle: () -> Unit,
    onToggleThread: (() -> Unit)? = null,
    onRetryThread: () -> Unit = {},
    threadMessages: List<SessionMessage>? = null,
    threadLoading: Boolean = false,
    threadError: String? = null,
    threadDenied: Boolean = false,
    elapsedSeconds: Long = 0L,
    worktreeBranch: String? = null,
    onRefreshThread: (() -> Unit)? = null,
    onOpenFullThread: (() -> Unit)? = null,
    threadOpenOverride: Boolean? = null,
) {
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val state = subStateOf(part)
    val holdReading = LocalHoldReadingPosition.current
    val armed = rememberMotionArmed()
    val reducedMotion = rememberReducedMotion()
    val running = state == SubState.RUNNING
    val threadOpen = threadOpenOverride ?: part.threadOpen
    var filesOpen by remember(part.subagentId) { mutableStateOf(false) }
    val display = LocalTranscriptDisplay.current
    var reasoningOpen by remember(part.subagentId, display.revision) { mutableStateOf<Boolean?>(null) }

    val fallbackStart = remember(part.subagentId) { nowMs }
    val elapsed =
        if (elapsedSeconds > 0L) {
            elapsedSeconds
        } else {
            ((nowMs - fallbackStart) / 1000L).coerceAtLeast(0L)
        }
    val containerShape = RoundedCornerShape(16.dp)
    val leadTint =
        when (state) {
            SubState.RUNNING -> p.accent
            SubState.DONE -> semantic.success
            SubState.FAILED -> semantic.danger
            SubState.INTERRUPTED -> semantic.warning
            SubState.QUEUED, SubState.UNCONFIRMED -> p.ink2
        }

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
                .semantics { contentDescription = "子任务详情，展开或收起" }
                .clickable(onClickLabel = "展开或收起子任务详情") {
                    holdReading()
                    onToggle()
                }.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            AppIcon(name = AppIconName.Sparkle, size = 16.dp, tint = leadTint)
            Spacer(Modifier.width(8.dp))
            Text(
                text = clip(part.goal, 40).ifEmpty { "子任务" },
                color = p.ink,
                style = typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            when (state) {
                SubState.QUEUED -> HermesTonalBadge(text = "等待开始", tone = HermesBadgeTone.Neutral, tabular = false)
                SubState.RUNNING -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        HermesTonalBadge(
                            text = if (elapsed > 0L) "已跑 ${fmtClock(elapsed)}" else "运行中",
                            tone = HermesBadgeTone.Primary,
                            tabular = true,
                        )
                        RunningDotOrIndicator(p)
                    }
                }
                SubState.DONE -> {
                    val doneText = "完成" + firstClause(part.summary, 30).let { if (it.isEmpty()) "" else " · $it" }
                    Row(
                        modifier =
                            Modifier
                                .widthIn(max = 186.dp)
                                .clip(CircleShape)
                                .background(semantic.successContainer, CircleShape)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(name = AppIconName.Check, size = 12.dp, tint = semantic.onSuccessContainer)
                        Text(
                            text = doneText,
                            color = semantic.onSuccessContainer,
                            style = typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                SubState.FAILED -> {
                    val why = firstClause(part.summary.ifBlank { part.preview }, 30)
                    Box(
                        modifier =
                            Modifier
                                .widthIn(max = 186.dp)
                                .clip(CircleShape)
                                .background(semantic.dangerContainer, CircleShape)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "失败" + if (why.isEmpty()) "" else " · $why",
                            color = semantic.onDangerContainer,
                            style = typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                SubState.INTERRUPTED -> HermesTonalBadge(text = "已中断", tone = HermesBadgeTone.Warning, tabular = false)
                SubState.UNCONFIRMED -> HermesTonalBadge(text = "状态待确认", tone = HermesBadgeTone.Neutral, tabular = false)
            }
            Spacer(Modifier.width(4.dp))
            AppIcon(
                name = AppIconName.ChevronRight,
                size = 16.dp,
                tint = p.ink2,
                modifier = Modifier.hermesChevron(part.open),
            )
        }

        if (part.open) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesEnter(armed, HermesMotion.REVEAL_MS, HermesMotion.revealRise)
                    .padding(start = 14.dp, end = 12.dp, top = 2.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!worktreeBranch.isNullOrBlank()) {
                    HermesTonalBadge(
                        text = "分支：${sanitizeWorktreeBranch(worktreeBranch)}",
                        tone = HermesBadgeTone.Neutral,
                        tabular = false,
                    )
                }
                DetailLabel(p, "目标")
                Text(part.goal, color = p.ink, style = typography.bodySmall)

                if (part.reasoning.isNotBlank()) {
                    val segment =
                        Part.Reasoning(
                            0,
                            part.reasoning,
                            fallbackStart,
                            done = !running,
                            userExpanded = reasoningOpen,
                            displayRevision = display.revision,
                        )
                    ReasoningBlock(
                        p = p,
                        segments = listOf(segment),
                        live = running,
                        onToggle = { reasoningOpen = !display.expanded(segment) },
                    )
                }
                if (part.currentTool.isNotBlank()) {
                    DetailLabel(p, if (running) "当前工具" else "最近工具")
                    Text(part.currentTool, color = p.ink2, style = typography.bodySmall)
                }
                if (part.toolCount > 0) {
                    Text("${part.toolCount} 次工具调用", color = p.ink2, style = typography.labelSmall.tabular())
                }
                if (running && part.preview.isNotBlank() && part.preview != part.currentTool) {
                    Text(part.preview, color = p.ink2, style = typography.bodySmall)
                }
                if (part.summary.isNotBlank()) {
                    DetailLabel(p, "摘要")
                    Text(part.summary, color = p.ink2, style = typography.bodySmall)
                }
                if (part.outputTail.isNotBlank()) {
                    DetailLabel(p, "输出末尾")
                    CodeBox(p, part.outputTail, maxHeightDp = 132, muted = true)
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .semantics { contentDescription = "文件清单，展开或收起" }
                        .clickable(onClickLabel = "展开或收起文件清单") { filesOpen = !filesOpen },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "读过 ${part.filesRead.size} 个 / 写过 ${part.filesWritten.size} 个",
                        color = p.ink2,
                        style = typography.labelMedium.tabular(),
                        modifier = Modifier.weight(1f),
                    )
                    AppIcon(
                        name = AppIconName.ChevronRight,
                        size = 16.dp,
                        tint = p.ink2,
                        modifier = Modifier.hermesChevron(filesOpen),
                    )
                }
                if (filesOpen) {
                    val all = (part.filesRead + part.filesWritten).mapNotNull(::sanitizeApprovalPath)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 160.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.chip)
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (all.isEmpty()) {
                                Text("（无文件记录）", color = p.ink2, style = typography.labelSmall)
                            } else {
                                all.forEach { path ->
                                    Text(
                                        path,
                                        color = p.ink2,
                                        style = typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    )
                                }
                            }
                        }
                    }
                }

                Text(
                    ledgerOf(part),
                    color = p.ink2,
                    style = typography.labelSmall.tabular(),
                )

                if (!part.childSessionId.isNullOrBlank() && onToggleThread != null) {
                    HermesButton(
                        text = if (threadOpen) "收起过程" else "查看过程",
                        style = HermesButtonStyle.Tonal,
                        onClick = {
                            holdReading()
                            onToggleThread()
                        },
                    )
                }

                if (threadOpen) {
                    val threadShape = RoundedCornerShape(12.dp)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(threadShape)
                            .background(p.chip, threadShape)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val msgs = threadMessages
                        when {
                            threadLoading || (msgs == null && threadError == null) -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(vertical = 4.dp),
                                ) {
                                    if (!reducedMotion) {
                                        LoadingIndicator(modifier = Modifier.size(16.dp), color = p.accent)
                                    }
                                    Text("正在读取子任务过程…", color = p.ink2, style = typography.bodySmall)
                                }
                            }
                            threadError != null -> {
                                SettingsNoticeCard(text = threadError.ifBlank { "暂无法读取子任务记录" }, tone = HermesBadgeTone.Danger)
                                if (!threadDenied) {
                                    HermesButton(
                                        text = "重试",
                                        style = HermesButtonStyle.Tonal,
                                        onClick = {
                                            holdReading()
                                            onRetryThread()
                                        },
                                    )
                                }
                            }
                            msgs.isNullOrEmpty() -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (running) "子任务刚启动，稍后可点右上角刷新" else "该子任务暂无可展示记录",
                                        color = p.ink2,
                                        style = typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (running && onRefreshThread != null) {
                                        HermesIconButton(
                                            icon = AppIconName.Refresh,
                                            contentDescription = "刷新子任务记录",
                                            compact = true,
                                            onClick = onRefreshThread,
                                        )
                                    }
                                }
                            }
                            else -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "共 ${msgs.size} 条记录",
                                        color = p.ink2,
                                        style = typography.labelSmall.tabular(),
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (running && onRefreshThread != null) {
                                        HermesIconButton(
                                            icon = AppIconName.Refresh,
                                            contentDescription = "刷新子任务记录",
                                            compact = true,
                                            onClick = onRefreshThread,
                                        )
                                    }
                                }
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 280.dp)
                                        .verticalScroll(rememberScrollState()),
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        msgs.forEach { m -> SubagentThreadMessageRow(p, m) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // Keep onOpenFullThread referenced for parameter compatibility without exposing removed full-thread chrome.
    if (onOpenFullThread != null && elapsed < 0L) onOpenFullThread()
}

/** 账目一行：任务序号 · 耗时 · token · 成本 · 模型 */
private fun ledgerOf(part: Part.Subagent): String =
    buildString {
        if (part.taskCount > 0) {
            append("任务 ${part.taskIndex + 1}/${part.taskCount} · ")
        }
        append("耗时 ${fmtClock(part.durationSeconds.toLong())}")
        append(" · token ${part.inputTokens}→${part.outputTokens}")
        if (part.costUsd > 0.0) {
            append(" · $")
            append(String.format(Locale.US, "%.4f", part.costUsd))
        }
        val m = part.model
        if (!m.isNullOrBlank()) append(" · $m")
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
    val armed = rememberMotionArmed()
    val reducedMotion = rememberReducedMotion()
    val open = display.expanded(part)
    val failed = toolIsFailed(part)
    val running = toolIsRunning(part)
    val mcp = remember(part.name, part.preview) { part.mcpLabel() }
    val link = part.name == LinkReaderTool
    val toolName = if (link) LinkReaderLabel else mcp ?: part.name.ifBlank { "工具" }
    val sourceHost = remember(link, part.preview) { if (link) linkHost(part.preview) else null }
    val reading = remember(link, part.result, fullOutputText, failed, open) {
        if (link && (open || failed)) readingResult(fullOutputText ?: part.result, failed) else null
    }
    if (link && open && !failed && truncated && fullOutputText == null && onLoadFullOutput != null) {
        // Expanding a saved link requests the stored result once. Never visit the site again.
        LaunchedEffect(part.callId, part.serverMessageId) {
            if (!fullOutputLoading && !fullOutputTooLarge) onLoadFullOutput()
        }
    }
    var fullOutputSheetOpen by remember(part.callId) { mutableStateOf(false) }
    var copiedFlash by remember(part.callId) { mutableIntStateOf(0) }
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
    val actionText = if (open) "收起" else "展开"
    val summary =
        when {
            open -> ""
            display.mode != TranscriptDisplayMode.Partial || mcp != null -> ""
            link -> reading ?: sourceHost.orEmpty()
            failed && part.result.isNotBlank() -> transcriptPreviewLine(part.result)
            running && part.progress.isNotBlank() -> transcriptPreviewLine(part.progress, tail = true)
            else -> transcriptPreviewLine(part.preview)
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
                .semantics { contentDescription = "工具 $toolName，$stateText，$actionText" }
                .clickable(role = Role.Button, onClickLabel = actionText) {
                    holdReading()
                    onToggle()
                }.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            AppIcon(name = AppIconName.Tool, size = 16.dp, tint = toolTint)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = toolName,
                    color = p.ink,
                    style = typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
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
                    .hermesEnter(armed, HermesMotion.REVEAL_MS, HermesMotion.revealRise)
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
                    if (fullOutputLoading) {
                        RunningDotOrIndicator(p)
                    } else if (!running && reading == null) {
                        Text("这条记录里没有可显示的正文。", color = p.ink2, style = typography.bodySmall)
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
                    if (truncated && !expandedFull && onLoadFullOutput != null) {
                        Text(
                            text =
                                if (!truncatedSizeHint.isNullOrBlank()) {
                                    "已折叠较长输出（$truncatedSizeHint）"
                                } else {
                                    "已折叠较长输出"
                                },
                            color = p.ink2,
                            style = typography.labelSmall.tabular(),
                        )
                        if (fullOutputTooLarge) {
                            SettingsNoticeCard(
                                text = "输出超过手机单条安全上限，仅显示截断预览",
                                tone = HermesBadgeTone.Danger,
                            )
                        } else if (!fullOutputError.isNullOrBlank()) {
                            SettingsNoticeCard(
                                text = fullOutputError,
                                tone = HermesBadgeTone.Danger,
                            )
                        }
                        if (!fullOutputTooLarge) {
                            HermesButton(
                                text =
                                    when {
                                        fullOutputLoading -> "加载中"
                                        !fullOutputError.isNullOrBlank() -> "重试加载"
                                        else -> "加载完整"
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
                if (!link && part.preview.isBlank() && activeOutput.isBlank()) {
                    Text("（无输出）", color = p.ink2, style = typography.labelSmall)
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ApprovalCard(
    p: Palette,
    part: Part.Approval,
    busy: Boolean,
    available: Boolean = true,
    blocked: Boolean = false,
    feedback: String? = null,
    compact: Boolean = false,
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
    val hasOnce = !editBlocked && part.choices.any { it.equals("once", true) }
    val hasDeny = part.choices.any { it.equals("deny", true) }
    val enabled = available && !busy && !blocked
    val cardShape = RoundedCornerShape(16.dp)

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
                !available -> null
                busy -> "提交中…"
                !feedback.isNullOrBlank() -> feedback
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
                        enabled = enabled,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSubmit("deny")
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (hasOnce) {
                    HermesButton(
                        text = "允许一次",
                        style = HermesButtonStyle.Primary,
                        enabled = enabled,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onSubmit("once")
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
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
