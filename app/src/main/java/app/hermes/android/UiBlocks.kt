package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Resources
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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

internal fun toolIsDeclined(part: Part.Tool): Boolean = !part.failed && part.status.equals("declined", ignoreCase = true)

internal fun toolIsPaused(part: Part.Tool): Boolean = part.status.equals("paused", ignoreCase = true)

internal fun toolIsFailed(part: Part.Tool): Boolean {
    val s = part.status.lowercase()
    return part.failed || s.contains("fail") || s.contains("error") || s.contains("失败")
}

internal fun toolIsRunning(part: Part.Tool): Boolean {
    if (toolIsFailed(part) || toolIsDeclined(part) || toolIsPaused(part)) return false
    val s = part.status.lowercase()
    val terminal =
        s.contains("complete") ||
            s.contains("done") ||
            s.contains("success") ||
            s.contains("finish") ||
            s.contains("完成") ||
            s.contains("declined") ||
            s.contains("paused") ||
            s.contains("已拒绝") ||
            s.contains("已暂停") ||
            part.durationMs > 0L
    return !terminal
}

@StringRes
internal fun toolDisplayStateRes(part: Part.Tool): Int =
    when {
        toolIsRunning(part) -> R.string.parity_top_running
        toolIsPaused(part) -> R.string.parity_tool_paused
        toolIsDeclined(part) -> R.string.parity_mobile_status_denied
        toolIsFailed(part) -> R.string.parity_mobile_status_failed
        else -> R.string.parity_tool_done
    }

internal fun toolDisplayStateLabel(
    part: Part.Tool,
    resources: Resources,
): String = resources.getString(toolDisplayStateRes(part))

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
    val paused = toolIsPaused(part)
    val declined = toolIsDeclined(part)
    val running = toolIsRunning(part)
    val link = part.name == LinkReaderTool
    val action = part.action()
    val locale = LocalHermesLocale.current
    val mcp = remember(part.name, part.preview, locale, context) { part.mcpLabel(context, locale) }
    val toolName = mcp ?: action.title(context, locale)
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
            running -> p.accent
            paused -> semantic.warning
            declined -> p.ink2
            failed -> semantic.danger
            else -> semantic.success
        }
    val stateText = stringResource(toolDisplayStateRes(part))
    val target = LocalToolLocations.current.resolve(part.target())
    val description = toolHeaderDescription(context, locale, toolName, target, stateText)
    val actionText =
        stringResource(if (open) R.string.parity_tool_hide_details else R.string.parity_tool_show_details)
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
                .semantics { contentDescription = description }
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
                    DeviceBadge(p, target, locale = locale)
                }
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        color = if (failed && !paused) semantic.danger else p.ink2,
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
                    HermesTonalBadge(text = stateText, tone = HermesBadgeTone.Primary, tabular = false)
                    RunningDotOrIndicator(p)
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesTonalBadge(
                        text = stateText,
                        tone =
                            when {
                                paused -> HermesBadgeTone.Warning
                                declined -> HermesBadgeTone.Neutral
                                failed -> HermesBadgeTone.Danger
                                else -> HermesBadgeTone.Success
                            },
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
                    DetailLabel(p, stringResource(R.string.parity_tool_name))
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
                                color = if (failed && !paused) semantic.danger else p.ink,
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
                                contentDescription = stringResource(R.string.parity_tool_copy_full_output),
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
                                    failed && !paused -> semantic.danger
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
                        text = stringResource(R.string.parity_tool_full_output, locale.isolateTitle(toolName)),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    HermesIconButton(
                        icon = AppIconName.Copy,
                        contentDescription = stringResource(R.string.parity_tool_copy_full_output),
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
                        color = if (failed && !paused) semantic.danger else p.ink,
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

internal fun formatResolvedApprovalDividerText(
    resolved: String,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String {
    val zh = locale == HermesLocale.ZH_CN
    return when (resolved.trim().lowercase()) {
        "once" -> if (zh) "已允许一次" else "Allowed once"
        "deny" -> if (zh) "已拒绝" else "Denied"
        "session" -> if (zh) "本会话已允许" else "Allowed for session"
        "always" -> if (zh) "已提交「始终允许」" else "Submitted Always allow"
        "invalid" -> if (zh) "审批已失效" else "Approval expired"
        else -> if (zh) (if (resolved.startsWith("已")) resolved else "已处理") else "Handled"
    }
}

internal fun formatApprovalSandboxBadges(
    part: Part.Approval,
    locale: HermesLocale = HermesLocale.ZH_CN,
): List<Pair<String, HermesBadgeTone>> {
    val zh = locale == HermesLocale.ZH_CN
    return buildList {
        part.access?.takeIf(String::isNotBlank)?.let { access ->
            if (access.equals("read_write", ignoreCase = true)) {
                add((if (zh) "读写" else "Read & write") to HermesBadgeTone.Warning)
            } else if (!access.equals("read", ignoreCase = true)) {
                add(redactApprovalCredentials(access) to HermesBadgeTone.Neutral)
            }
        }
        part.risk?.takeIf(String::isNotBlank)?.let { risk ->
            val safeRisk = redactApprovalCredentials(risk).trim()
            val lower = safeRisk.lowercase()
            when {
                "high" in lower || "critical" in lower || "高" in safeRisk ->
                    add((if (zh) "高风险" else "High risk") to HermesBadgeTone.Danger)
                "medium" in lower || "warn" in lower || "中" in safeRisk ->
                    add((if (zh) "中风险" else "Medium risk") to HermesBadgeTone.Warning)
            }
        }
    }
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
    allowSession: Boolean = false,
    allowPermanent: Boolean = part.allowPermanent,
    onSubmitWithReason: ((choice: String, reason: String?) -> Unit)? = null,
    onSubmitWithInclude: ((choice: String, reason: String?, include: List<Int>?) -> Unit)? = null,
    showSessionContext: Boolean = false,
    progressiveLongerApproval: Boolean = false,
    onSubmit: (choice: String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val keyboard = LocalSoftwareKeyboardController.current
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val localizedResources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    val copy = remember(localizedResources) { approvalUiCopy(localizedResources) }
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
                text = formatResolvedApprovalDividerText(resolved, locale),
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
    val reviewModel =
        remember(part, target, reviewContext, localizedResources) {
            buildApprovalReviewModel(part, target, reviewContext, localizedResources)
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
    val onceLabel =
        if (showJobsChecklist) {
            copy.allowSelected(validInclude.size)
        } else {
            copy.allowOnce
        }
    val hasDeny = "deny" in part.choices
    val canExpand = part.canExpandScope() && !editBlocked && part.edit == null
    val hasSession = allowSession && canExpand && "session" in part.choices
    val hasAlways = allowPermanent && part.allowPermanent && canExpand && "always" in part.choices
    val enabled = available && !busy && !blocked && !expired
    val cardShape = RoundedCornerShape(16.dp)
    var showReasonInput by remember(part) { mutableStateOf(false) }
    var denialReason by remember(part) { mutableStateOf("") }
    val denialIssue = remember(denialReason, locale) { denialReason.trim().denialReasonIssue(locale) }
    // 断连、撤权、忙碌或超时后立即撤销未完成的扩大授权二次确认与已展开的更长授权选项，绝不自动续做。
    var confirming by remember(part, enabled, hasSession, hasAlways, progressiveLongerApproval) {
        mutableStateOf<ApprovalExpansionScope?>(null)
    }
    var longerOptionsExpanded by remember(part, enabled, hasSession, hasAlways, progressiveLongerApproval) {
        mutableStateOf(false)
    }
    val sandboxBadges = remember(part, locale) { formatApprovalSandboxBadges(part, locale) }

    fun submitDecision(
        choice: String,
        reason: String? = null,
    ) {
        if (!enabled || expired) return
        keyboard?.hide()
        val cleanReason = if (choice == "deny") reason.checkedDenialReason(locale) else null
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
                    text = copy.editUnavailable,
                    color = semantic.danger,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            }
            reviewModel.commandText.isNotBlank() -> {
                ApprovalCommandPreview(
                    label = copy.pendingActionLabel,
                    command = reviewModel.commandText,
                    compact = compact,
                    testTag = "approval-command-preview",
                )
            }
            reviewModel.missingAction -> {
                Text(
                    text = copy.missingActionText,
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
        val factsToDisplay = if (showJobsChecklist) rawFacts.filterNot { it.label == copy.relatedJobsLabel } else rawFacts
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

        ApprovalSummarySection(
            summaryText = reviewModel.summaryText,
            rawDetail = reviewModel.summaryRawDetail,
            resetKey = part.requestId,
        )

        val statusNote =
            when {
                busy -> copy.statusSubmitting
                expired -> copy.statusExpired
                part.jobsUnavailable -> copy.statusJobsUnavailable
                hasBlankTargetJob -> copy.statusBlankTargetJob
                hasJobs && onSubmitWithInclude == null -> copy.statusJobsChecklistUnsupported
                showJobsChecklist && validInclude.isEmpty() -> copy.statusJobsNoneSelected
                !feedback.isNullOrBlank() -> feedback
                !available -> copy.statusUnavailable
                blocked -> copy.statusBlocked
                !canExpand && ("session" in part.choices || "always" in part.choices) && part.edit == null && !part.editUnavailable ->
                    copy.statusExpansionBlocked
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
                locale = locale,
            ) { denialReason = it }
        }

        ApprovalDecisionButtons(
            hasDeny = hasDeny,
            hasOnce = hasOnce,
            enabled = enabled,
            denyEnabled = denialIssue == null,
            onceLabel = onceLabel,
            onceEnabled = onceEnabled,
            onDeny = { submitDecision("deny", denialReason) },
            onOnce = { submitDecision("once") },
        )

        val showReasonToggle = canOfferReason && !showReasonInput
        val expansionVisibility =
            resolveApprovalExpansionVisibility(
                enabled = enabled,
                hasSession = hasSession,
                hasAlways = hasAlways,
                progressive = progressiveLongerApproval,
                expanded = longerOptionsExpanded,
            )
        ApprovalSecondaryActionsRow(
            showReasonToggle = showReasonToggle,
            expansionVisibility = expansionVisibility,
            onShowReason = { showReasonInput = true },
            onShowLongerOptions = { longerOptionsExpanded = true },
            onExpandScope = { scope ->
                keyboard?.hide()
                confirming = scope
            },
        )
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
