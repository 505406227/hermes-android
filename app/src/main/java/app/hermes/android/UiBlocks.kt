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
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.ensureMinimumContrast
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
}

internal fun subStateOf(part: Part.Subagent): SubState? = subStateOf(part.status)

internal fun subStateOf(status: String): SubState? =
    when (status.trim().lowercase()) {
        "queued", "pending", "排队中" -> SubState.QUEUED
        "running", "active", "运行中" -> SubState.RUNNING
        "complete", "completed", "done", "success", "succeeded", "finished", "完成", "已完成" -> SubState.DONE
        "fail", "failed", "error", "timeout", "timed_out", "失败" -> SubState.FAILED
        "interrupted", "cancelled", "canceled", "stopped", "中断", "已中断", "已停" -> SubState.INTERRUPTED
        else -> null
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
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = if (expandedFull) 320.dp else 160.dp)
                            .clip(resultShape)
                            .background(p.chip, resultShape)
                            .verticalScroll(rememberScrollState())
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
        part.access?.takeIf(String::isNotBlank)?.let { access ->
            if (access.equals("read_write", ignoreCase = true)) {
                add("读写" to HermesBadgeTone.Warning)
            } else if (!access.equals("read", ignoreCase = true)) {
                add(redactApprovalCredentials(access) to HermesBadgeTone.Neutral)
            }
        }
        part.risk?.takeIf(String::isNotBlank)?.let { risk ->
            val safeRisk = redactApprovalCredentials(risk).trim()
            val lower = safeRisk.lowercase()
            when {
                "high" in lower || "critical" in lower || "高" in safeRisk ->
                    add("高风险" to HermesBadgeTone.Danger)
                "medium" in lower || "warn" in lower || "中" in safeRisk ->
                    add("中风险" to HermesBadgeTone.Warning)
            }
        }
    }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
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
    onSubmitWithInclude: ((choice: String, reason: String?, include: List<Int>?) -> Unit)? = null,
    showSessionContext: Boolean = false,
    onSubmit: (choice: String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val keyboard = LocalSoftwareKeyboardController.current
    val resolved = part.resolved
    if (resolved == null) {
        SelfAppControlGuard.ProtectScreen()
    }

    // 已处理：原位缩成一条居中细分隔线文字（不弹 Toast）
    if (resolved != null) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = true) {},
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

    val deadline = part.expiresAt
    val expired by produceState(initialValue = part.promptExpired(), part, deadline) {
        if (deadline == null) {
            value = false
            return@produceState
        }
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0L) {
            value = true
            return@produceState
        }
        value = false
        delay(remaining)
        value = true
    }

    val locations = LocalToolLocations.current
    val target = part.toolName?.let { locations.resolve(ToolTarget("", it, part.device)) }
    val reviewContext = LocalApprovalReviewContext.current
    val reviewModel = remember(part, target, reviewContext) { buildApprovalReviewModel(part, target, reviewContext) }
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
    val hasJobs = part.jobs.isNotEmpty()
    val hasBlankTargetJob = part.jobs.any { !it.hasVisibleTarget() }
    val showJobsChecklist = hasJobs && !part.jobsUnavailable && !hasBlankTargetJob && onSubmitWithInclude != null
    var selectedJobIndices by rememberSelectedApprovalJobIndices(part)
    val validInclude =
        remember(part.jobs, selectedJobIndices) {
            part.jobs
                .map { it.index }
                .filter { it in selectedJobIndices }
                .sorted()
        }
    val hasOnce =
        !editBlocked &&
            !part.jobsUnavailable &&
            !hasBlankTargetJob &&
            (!hasJobs || onSubmitWithInclude != null) &&
            !reviewModel.missingAction &&
            "once" in part.choices
    val onceEnabled = !hasJobs || validInclude.isNotEmpty()
    val onceLabel = if (showJobsChecklist) "允许所选 (${validInclude.size})" else "允许一次"
    val hasDeny = "deny" in part.choices
    val canExpand = part.canExpandScope() && !editBlocked && part.edit == null
    val hasSession = allowSession && canExpand && "session" in part.choices
    val hasAlways = allowPermanent && part.allowPermanent && canExpand && "always" in part.choices
    val enabled = available && !busy && !blocked && !expired
    val cardShape = RoundedCornerShape(16.dp)
    var showReasonInput by remember(part) { mutableStateOf(false) }
    var denialReason by remember(part) { mutableStateOf("") }
    val denialIssue = remember(denialReason) { denialReason.trim().denialReasonIssue() }
    // 断连、撤权、忙碌或超时后立即撤销未完成的扩大授权二次确认，绝不自动续做。
    var confirming by remember(part, enabled, hasSession, hasAlways) { mutableStateOf<ApprovalExpansionScope?>(null) }
    val sandboxBadges = remember(part) { formatApprovalSandboxBadges(part) }

    fun submitDecision(
        choice: String,
        reason: String? = null,
    ) {
        if (!enabled || expired) return
        keyboard?.hide()
        val cleanReason = if (choice == "deny") reason.checkedDenialReason() else null
        if (hasJobs && choice != "deny") {
            if (onSubmitWithInclude != null && !hasBlankTargetJob && validInclude.isNotEmpty()) {
                onSubmitWithInclude(choice, null, validInclude)
            }
            return
        }
        if (onSubmitWithReason != null) {
            onSubmitWithReason(choice, cleanReason)
        } else if (onSubmitWithInclude != null) {
            onSubmitWithInclude(choice, cleanReason, null)
        } else {
            onSubmit(choice)
        }
    }

    val activeConfirmation = confirming
    if (activeConfirmation != null && enabled) {
        ApprovalExpansionConfirmPanel(
            scope = activeConfirmation,
            part = part,
            model = reviewModel,
            compact = compact,
            enabled = enabled,
            onCancel = { confirming = null },
            onConfirm = {
                confirming = null
                submitDecision(if (activeConfirmation == ApprovalExpansionScope.Always) "always" else "session")
            },
        )
        return
    }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(scheme.surfaceContainerLow, cardShape)
                .border(1.5.dp, semantic.warning, cardShape)
                .padding(if (compact) 12.dp else 16.dp)
                .testTag("approval-card"),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        ApprovalReviewHeader(
            p = p,
            title = reviewModel.title,
            countdownText = if (expired) null else reviewContext?.countdownText,
            target = target,
            sandboxBadges = sandboxBadges,
        )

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
            reviewModel.commandText.isNotBlank() -> {
                ApprovalCommandPreview(
                    label = "待执行操作",
                    command = reviewModel.commandText,
                    compact = compact,
                    testTag = "approval-command-preview",
                )
            }
            reviewModel.missingAction -> {
                Text(
                    text = "操作内容：$APPROVAL_UNSPECIFIED",
                    color = semantic.warning,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        val rawFacts =
            if (showSessionContext) {
                reviewModel.contextFacts + reviewModel.scopeFacts
            } else {
                reviewModel.scopeFacts
            }
        val factsToDisplay = if (showJobsChecklist) rawFacts.filterNot { it.label == "关联任务" } else rawFacts
        ApprovalFactList(
            facts = factsToDisplay,
            compact = compact,
        )

        if (showJobsChecklist) {
            ApprovalJobsChecklist(
                jobs = part.jobs,
                selectedIndices = selectedJobIndices,
                enabled = enabled,
                onToggle = { index ->
                    selectedJobIndices =
                        if (index in selectedJobIndices) {
                            selectedJobIndices - index
                        } else {
                            selectedJobIndices + index
                        }
                },
                onSelectAll = { selectedJobIndices = part.jobs.mapTo(LinkedHashSet()) { it.index } },
                onClearAll = { selectedJobIndices = emptySet() },
            )
        }

        if (reviewModel.summaryText.isNotBlank()) {
            Text(
                text = reviewModel.summaryText,
                color = scheme.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
        }

        val statusNote =
            when {
                busy -> "提交中…"
                expired -> "审批已超时，无法再提交。"
                part.jobsUnavailable -> "任务清单数据不完整或校验失败，为防误放行已禁止批准，请点击「拒绝」或重新发起。"
                hasBlankTargetJob -> "任务清单中存在缺少名称或说明的记录，为防误放行已禁止批准，请点击「拒绝」或重新发起。"
                hasJobs && onSubmitWithInclude == null -> "当前入口暂不支持逐项勾选，请打开原会话处理或点击「拒绝」。"
                showJobsChecklist && validInclude.isEmpty() -> "未勾选任何任务。请至少勾选一项，或点击「拒绝」全部放弃。"
                !feedback.isNullOrBlank() -> feedback
                !available -> "暂时无法提交。请核对原会话和连接。"
                blocked -> "请先核对上一项操作。"
                !canExpand && ("session" in part.choices || "always" in part.choices) && part.edit == null && !part.editUnavailable ->
                    "动作或目标未核实，不允许扩大授权范围。"
                else -> null
            }
        if (statusNote != null) {
            ApprovalStatusText(text = statusNote, isError = expired)
        }

        val canOfferReason = hasDeny && enabled && onSubmitWithReason != null
        if (canOfferReason && showReasonInput) {
            DenialReasonInput(
                value = denialReason,
                issue = denialIssue,
                enabled = enabled,
            ) { denialReason = it }
        }

        ApprovalDecisionButtons(
            hasDeny = hasDeny,
            hasOnce = hasOnce,
            hasSession = false,
            hasAlways = false,
            enabled = enabled,
            denyEnabled = denialIssue == null,
            onceLabel = onceLabel,
            onceEnabled = onceEnabled,
            onDeny = { submitDecision("deny", denialReason) },
            onOnce = { submitDecision("once") },
            onExpand = { scope ->
                keyboard?.hide()
                confirming = scope
            },
        )

        val showReasonToggle = canOfferReason && !showReasonInput
        if (showReasonToggle || (enabled && (hasSession || hasAlways))) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (showReasonToggle) {
                    HermesButton(
                        text = "附带拒绝原因",
                        style = HermesButtonStyle.Text,
                        onClick = { showReasonInput = true },
                    )
                }
                if (enabled && hasSession) {
                    HermesButton(
                        text = "本会话允许",
                        style = HermesButtonStyle.Text,
                        onClick = {
                            keyboard?.hide()
                            confirming = ApprovalExpansionScope.Session
                        },
                    )
                }
                if (enabled && hasAlways) {
                    HermesButton(
                        text = "始终允许",
                        style = HermesButtonStyle.Text,
                        destructive = true,
                        onClick = {
                            keyboard?.hide()
                            confirming = ApprovalExpansionScope.Always
                        },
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
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(semantic.dangerContainer, shape)
            .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            color = semantic.onDangerContainer,
            style = typography.bodySmall,
            modifier = Modifier.weight(1f).padding(vertical = 6.dp),
        )
        Box(
            modifier =
                Modifier
                    .defaultMinSize(minWidth = HandTarget, minHeight = HandTarget)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClick = onRetry)
                    .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = actionLabel,
                color = ensureMinimumContrast(semantic.danger, semantic.dangerContainer, 4.5),
                style = typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}
