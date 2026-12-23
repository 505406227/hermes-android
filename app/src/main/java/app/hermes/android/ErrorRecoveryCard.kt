package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.delay
import java.time.ZoneId

/**
 * Stateful controller pairing [ErrorRecoveryClassifier] and [RetryAfterScheduler] for a session.
 * Returning to screen updates visibility/countdowns only and never auto-resends.
 */
internal class ErrorRecoveryController(
    val scheduler: RetryAfterScheduler,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    val recoveries = TaskRecoveries()
    var visibleCard by mutableStateOf<Pair<RecoveryTicket, BringIntoViewRequester>?>(null)
    private val armedReports = mutableMapOf<String, StructuredErrorReport>()

    private var restored = false

    fun invalidateUnwitnessedJobs() {
        if (restored) return
        restored = true
        scheduler.restoreAfterProcessRestart(RetryContextSnapshot("", "", revoked = true))
    }

    fun acknowledge(task: ArmedRetryTask) {
        if (armedReports.remove(task.taskId) === activeReport) dismissError()
    }

    var activeReport by mutableStateOf<StructuredErrorReport?>(null)
        private set

    fun presentError(signal: ErrorSignal): StructuredErrorReport {
        val report = ErrorRecoveryClassifier.classify(signal)
        activeReport = report
        return report
    }

    fun presentReport(report: StructuredErrorReport) {
        activeReport = report
    }

    fun dismissError() {
        activeReport = null
    }

    fun armRetryOnce(
        scope: RetryExecutionScope,
        turnOrRequestId: String,
        payloadText: String,
        allowBackgroundExecution: Boolean = true,
    ): ArmRetryOutcome {
        val report =
            activeReport
                ?: return ArmRetryOutcome.Rejected(
                    RetryInvalidationReason.POLICY_DISALLOWED,
                    "当前没有可预约重试的错误记录",
                )
        return scheduler
            .armRetryOnce(
                report = report,
                scope = scope,
                turnOrRequestId = turnOrRequestId,
                payloadText = payloadText,
                allowBackgroundExecution = allowBackgroundExecution,
                nowMs = nowProvider(),
            ).also { if (it is ArmRetryOutcome.Armed) armedReports[it.task.taskId] = report }
    }

    fun cancelArmedRetry(taskId: String): Boolean = scheduler.cancelByUser(taskId)

    fun onScreenReturned(context: RetryContextSnapshot) {
        scheduler.onScreenReturned(context, nowProvider())
    }
}

private fun errorBadgeTone(category: ErrorRecoveryCategory): HermesBadgeTone =
    when (category) {
        ErrorRecoveryCategory.AUTH,
        ErrorRecoveryCategory.ACCOUNT,
        ErrorRecoveryCategory.BILLING_PAYMENT,
        ErrorRecoveryCategory.PERMISSION,
        ErrorRecoveryCategory.DISK,
        -> HermesBadgeTone.Danger

        ErrorRecoveryCategory.MODEL,
        ErrorRecoveryCategory.PROVIDER,
        ErrorRecoveryCategory.ENDPOINT,
        ErrorRecoveryCategory.QUOTA,
        ErrorRecoveryCategory.RATE_LIMIT,
        ErrorRecoveryCategory.TOOL,
        ErrorRecoveryCategory.LOCAL_RUNTIME,
        -> HermesBadgeTone.Warning

        ErrorRecoveryCategory.NETWORK,
        ErrorRecoveryCategory.STREAM,
        ErrorRecoveryCategory.GATEWAY,
        -> HermesBadgeTone.Waiting
    }

/**
 * Structured Section H error recovery card displaying:
 * - Error category badge, concrete cause, and source attribution
 * - Partial execution / side-effect warning and draft preservation notice
 * - Live local wall-clock time, remaining duration, and tabular countdown when credible retryAfter exists
 * - Arm "恢复后重试一次" & cancel controls when eligible
 * - Contextual recovery actions (never offering blind retry for deterministic non-retryable failures)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ErrorRecoveryCard(
    report: StructuredErrorReport,
    armedTask: ArmedRetryTask? = null,
    onAction: (ErrorRecoveryAction) -> Unit,
    onArmRetryAfter: (() -> Unit)? = null,
    onCancelArmedRetry: ((String) -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    zoneId: ZoneId = ZoneId.systemDefault(),
    nowProvider: () -> Long = System::currentTimeMillis,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val shape = RoundedCornerShape(20.dp)
    val tone = errorBadgeTone(report.category)
    val toneColors = hermesToneColors(tone)
    var detailsExpanded by remember(report.occurredAtMs, report.errorCode) { mutableStateOf(false) }

    val retryTargetEpochMs =
        armedTask?.takeIf { it.status == ArmedRetryStatus.ARMED }?.retryAtEpochMs
            ?: report.retryAfter?.retryAtEpochMs

    var tickNowMs by remember(retryTargetEpochMs) { mutableLongStateOf(nowProvider()) }
    LaunchedEffect(retryTargetEpochMs) {
        if (retryTargetEpochMs == null) return@LaunchedEffect
        while (true) {
            val current = nowProvider()
            tickNowMs = current
            if (current >= retryTargetEpochMs) break
            delay(1_000L)
        }
    }

    val countdown =
        retryTargetEpochMs?.let { target ->
            formatRetryCountdown(retryAtEpochMs = target, nowMs = tickNowMs, zoneId = zoneId)
        }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .border(1.dp, toneColors.container.copy(alpha = 0.9f), shape)
                .padding(14.dp)
                .testTag("error-recovery-card:${report.category.name}"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header row: Category pill + Attribution + Dismiss
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (report.interruptedDuringModelWait) {
                Text(
                    text = report.title,
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            } else {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    HermesTonalBadge(text = report.category.labelZh, tone = tone, tabular = false)
                    Text(
                        text = report.attribution.summaryLabel(),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (onDismiss != null) {
                HermesIconButton(
                    icon = AppIconName.Close,
                    contentDescription = "收起错误卡片",
                    onClick = onDismiss,
                    compact = true,
                    glyphSize = 18.dp,
                )
            }
        }

        // Title & concrete cause
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!report.interruptedDuringModelWait) {
                Text(
                    text = report.title,
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = report.cause,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // Side-effect / partial execution / draft preserved callouts
        if (report.partialState.hasPossibleSideEffects) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(semantic.warningContainer)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppIcon(
                    name = AppIconName.Shield,
                    size = 16.dp,
                    tint = semantic.onWarningContainer,
                )
                Text(
                    text =
                        if (report.partialState.executedToolCount > 0) {
                            "已有 ${report.partialState.executedToolCount} 项工具调用可能生效，重试前请先核对部分结果。"
                        } else {
                            "部分操作可能已生效。请先核对记录。"
                        },
                    color = semantic.onWarningContainer,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (report.partialState.draftPreserved) {
            Text(
                text = "原稿已保留。返回页面不会重发。",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
            )
        }

        // Credible Retry-After panel with local wall-clock time, remaining duration & live countdown
        if (countdown != null) {
            RetryAfterCountdownSection(
                countdown = countdown,
                canArm = report.retryPolicy.canArmAutoRetry && onArmRetryAfter != null,
                armedTask = armedTask,
                onArm = onArmRetryAfter,
                onCancel = onCancelArmedRetry,
            )
        } else if (armedTask?.status == ArmedRetryStatus.INVALIDATED && armedTask.invalidationReason != null) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(scheme.surfaceContainerHigh)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = armedTask.invalidationReason.labelZh,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }

        // Contextual recovery actions (excluding ARM_RETRY_AFTER when already handled in countdown panel)
        val actionItems =
            remember(report.actions, countdown != null, armedTask?.status) {
                report.actions.filterNot { action ->
                    countdown != null &&
                        action.kind == ErrorRecoveryActionKind.ARM_RETRY_AFTER ||
                        armedTask?.isActive == true &&
                        action.kind == ErrorRecoveryActionKind.RETRY_IN_PLACE
                }
            }

        if (actionItems.isNotEmpty()) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 320.dp || LocalDensity.current.fontScale >= 1.3f
                val buttons: @Composable () -> Unit = {
                    actionItems.forEach { action ->
                        HermesButton(
                            text = action.label,
                            onClick = { onAction(action) },
                            style = if (action.primary) HermesButtonStyle.Primary else HermesButtonStyle.Tonal,
                            leadingIcon = action.kind.icon,
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = stacked,
                            modifier =
                                (if (stacked) Modifier.fillMaxWidth() else Modifier)
                                    .testTag("error-action:${action.kind.name}"),
                        )
                    }
                }
                if (stacked) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) { buttons() }
                }
            }
        }

        // Expandable sanitized technical details
        val hasTechnical =
            report.httpStatus != null ||
                !report.errorCode.isNullOrBlank() ||
                !report.technicalSummary.isNullOrBlank() ||
                !report.attribution.requestId.isNullOrBlank()
        if (hasTechnical) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = HandTarget)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(role = Role.Button) { detailsExpanded = !detailsExpanded }
                            .semantics { contentDescription = "展开或收起技术诊断信息" }
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (detailsExpanded) "收起诊断详情" else "查看诊断详情",
                        modifier = Modifier.weight(1f, fill = false),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                    )
                    AppIcon(
                        name = if (detailsExpanded) AppIconName.ChevronDown else AppIconName.ChevronRight,
                        size = 14.dp,
                        tint = scheme.onSurfaceVariant,
                    )
                }
                if (detailsExpanded) {
                    val lines =
                        buildList {
                            add("分类：${report.category.labelEn}")
                            report.errorLayer?.let { add("层级：$it") }
                            report.errorCode?.let { add("错误码：$it") }
                            report.httpStatus?.let { add("状态码：$it") }
                            report.attribution.requestId?.let { add("请求号：$it") }
                            report.technicalSummary?.let { add("摘要：$it") }
                        }
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(scheme.surfaceContainerHighest)
                                .padding(10.dp),
                    ) {
                        Text(
                            text = lines.joinToString("\n"),
                            color = scheme.onSurfaceVariant,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RetryAfterCountdownSection(
    countdown: RetryCountdownSnapshot,
    canArm: Boolean,
    armedTask: ArmedRetryTask?,
    onArm: (() -> Unit)?,
    onCancel: ((String) -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val isArmed = armedTask?.status == ArmedRetryStatus.ARMED
    val isExecuting = armedTask?.status == ArmedRetryStatus.EXECUTING
    val isInvalidated = armedTask?.status == ArmedRetryStatus.INVALIDATED
    val isCompleted = armedTask?.status == ArmedRetryStatus.COMPLETED_ONCE

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(scheme.surfaceContainerHigh)
                .padding(12.dp)
                .testTag("error-retry-after-panel"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "预计本地时间 ${countdown.localWallClockText} 恢复",
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text =
                        if (countdown.isReady) {
                            "已到达预计恢复时间"
                        } else {
                            "剩余 ${countdown.remainingDurationText}"
                        },
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            HermesTonalBadge(
                text = countdown.compactCountdownText,
                tone = if (isArmed) HermesBadgeTone.Primary else HermesBadgeTone.Warning,
                tabular = true,
            )
        }

        when {
            isArmed -> {
                Text(
                    text = "已预约一次。修改原稿、切换网络或账号、撤权或重启应用后失效。",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
                if (onCancel != null) {
                    HermesButton(
                        text = "取消自动重试",
                        maxLines = Int.MAX_VALUE,
                        onClick = { onCancel(armedTask.taskId) },
                        style = HermesButtonStyle.Tonal,
                        leadingIcon = AppIconName.Close,
                        modifier = Modifier.testTag("error-cancel-armed-retry"),
                    )
                }
            }
            isExecuting -> {
                HermesTonalBadge(
                    text = "正在核对重试回执…",
                    tone = HermesBadgeTone.Primary,
                    tabular = false,
                )
            }
            isCompleted -> {
                HermesTonalBadge(
                    text = "Hermes 已接收重试消息",
                    tone = HermesBadgeTone.Success,
                    tabular = false,
                )
            }
            isInvalidated -> {
                Text(
                    text = armedTask.invalidationReason?.labelZh ?: "自动重试已失效",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            armedTask?.status == ArmedRetryStatus.FAILED_EXECUTION -> {
                Text("未确认送达。请核对记录。", style = MaterialTheme.typography.labelSmall)
            }
            canArm && onArm != null && !countdown.isReady -> {
                HermesButton(
                    text = "恢复后重试一次",
                    maxLines = Int.MAX_VALUE,
                    onClick = onArm,
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Cron,
                    modifier = Modifier.testTag("error-arm-retry-after"),
                )
            }
        }
    }
}

/**
 * Selects the armed retry task relevant to the currently displayed [report].
 * Historical terminal tasks from earlier errors (`armedAtEpochMs < report.occurredAtMs`) are
 * excluded so they never permanently block arming retries for subsequent errors in the same session.
 */
internal fun resolveErrorTaskForReport(
    tasks: List<ArmedRetryTask>,
    scope: RetryExecutionScope,
    report: StructuredErrorReport,
): ArmedRetryTask? {
    val scoped =
        tasks.filter {
            it.scope.normalizedServerOrigin == scope.normalizedServerOrigin &&
                it.scope.accountId == scope.accountId &&
                it.scope.botProfile == scope.botProfile &&
                it.scope.sessionId == scope.sessionId &&
                it.scope.authEpoch == scope.authEpoch &&
                it.scope.grantRevision == scope.grantRevision &&
                it.scope.sessionTurnEpoch == scope.sessionTurnEpoch &&
                it.armedAtEpochMs >= report.occurredAtMs
        }
    scoped.firstOrNull { it.isActive }?.let { return it }
    return scoped
        .filter { it.armedAtEpochMs >= report.occurredAtMs }
        .maxByOrNull { it.armedAtEpochMs }
}
