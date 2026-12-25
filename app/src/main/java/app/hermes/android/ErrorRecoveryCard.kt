package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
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

/**
 * Places failed or unconfirmed draft text back into the composer as an UNSENT draft.
 * Never auto-resends and never overwrites a distinct unsent draft the user is actively typing
 * unless [appendWhenNonEmpty] is explicitly set.
 */
internal fun returnFailedDraftToComposer(
    session: SessionState,
    failedText: String,
    appendWhenNonEmpty: Boolean = false,
): Boolean {
    val clean = failedText.trim()
    if (clean.isEmpty()) return false
    val current = session.input
    return when {
        current.isBlank() -> {
            session.input = failedText
            true
        }
        current == failedText -> true
        appendWhenNonEmpty -> {
            session.input = appendQueuedText(current, failedText)
            true
        }
        else -> false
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

internal fun formatCompactErrorPillText(
    report: StructuredErrorReport,
    countdownText: String? = null,
): String {
    val base =
        when {
            report.interruptedDuringModelWait || report.title == "任务已中断" -> "任务已中断"
            report.category == ErrorRecoveryCategory.RATE_LIMIT || report.httpStatus == 429 -> "429 · 频率上限"
            report.category == ErrorRecoveryCategory.QUOTA -> "额度已用尽"
            report.category == ErrorRecoveryCategory.AUTH -> "认证失效"
            report.category == ErrorRecoveryCategory.BILLING_PAYMENT -> "账单或额度异常"
            report.category == ErrorRecoveryCategory.NETWORK -> "网络未连接"
            report.category == ErrorRecoveryCategory.STREAM -> "连接中断"
            report.category == ErrorRecoveryCategory.GATEWAY -> "服务暂不可用"
            report.category == ErrorRecoveryCategory.MODEL -> "模型不可用"
            report.category == ErrorRecoveryCategory.PROVIDER -> "服务商异常"
            report.category == ErrorRecoveryCategory.ENDPOINT -> "接口配置异常"
            report.category == ErrorRecoveryCategory.PERMISSION -> "缺少权限"
            report.category == ErrorRecoveryCategory.DISK -> "存储空间不足"
            report.category == ErrorRecoveryCategory.TOOL -> "工具执行失败"
            report.category == ErrorRecoveryCategory.LOCAL_RUNTIME -> "本机服务异常"
            report.category == ErrorRecoveryCategory.ACCOUNT -> "账号异常"
            else -> "发送失败"
        }
    return if (countdownText.isNullOrBlank()) base else "$base · $countdownText"
}

internal fun compactErrorActionLabel(kind: ErrorRecoveryActionKind): String =
    when (kind) {
        ErrorRecoveryActionKind.SWITCH_MODEL -> "换模型"
        ErrorRecoveryActionKind.SWITCH_PROVIDER -> "换服务商"
        ErrorRecoveryActionKind.RELOGIN -> "去登录"
        ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA -> "看额度"
        ErrorRecoveryActionKind.RECONNECT -> "重连"
        ErrorRecoveryActionKind.RETRY_IN_PLACE -> "重试"
        ErrorRecoveryActionKind.ARM_RETRY_AFTER -> "恢复后重试"
        ErrorRecoveryActionKind.CANCEL_ARMED_RETRY -> "取消预约"
        ErrorRecoveryActionKind.RECOVER_DRAFT -> "放回输入框"
        ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS -> "查看状态"
        ErrorRecoveryActionKind.COMPACT_CONTEXT -> "压缩"
        ErrorRecoveryActionKind.OPEN_ENDPOINT_SETTINGS -> "检查配置"
        ErrorRecoveryActionKind.RESTART_LOCAL_RUNTIME -> "重启服务"
        ErrorRecoveryActionKind.FREE_STORAGE -> "看存储"
        ErrorRecoveryActionKind.OPEN_PERMISSIONS_OR_GRANTS -> "去授权"
        ErrorRecoveryActionKind.START_NEW_CHAT -> "新对话"
        ErrorRecoveryActionKind.OPEN_LOGS -> "看日志"
        ErrorRecoveryActionKind.RUN_DOCTOR -> "诊断"
    }

/** Picks at most one crisp, safe action for the lightweight error pill (never a wall of buttons). */
internal fun selectPrimaryPillAction(report: StructuredErrorReport): ErrorRecoveryAction? {
    val priority =
        listOf(
            ErrorRecoveryActionKind.SWITCH_MODEL,
            ErrorRecoveryActionKind.RELOGIN,
            ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA,
            ErrorRecoveryActionKind.OPEN_PERMISSIONS_OR_GRANTS,
            ErrorRecoveryActionKind.OPEN_ENDPOINT_SETTINGS,
            ErrorRecoveryActionKind.COMPACT_CONTEXT,
            ErrorRecoveryActionKind.RECONNECT,
            ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS,
            ErrorRecoveryActionKind.RETRY_IN_PLACE,
            ErrorRecoveryActionKind.RECOVER_DRAFT,
            ErrorRecoveryActionKind.SWITCH_PROVIDER,
            ErrorRecoveryActionKind.RESTART_LOCAL_RUNTIME,
            ErrorRecoveryActionKind.FREE_STORAGE,
            ErrorRecoveryActionKind.START_NEW_CHAT,
        )
    val allowed =
        report.actions.filter { action ->
            action.kind != ErrorRecoveryActionKind.RETRY_IN_PLACE ||
                (report.retryPolicy.allowBlindManualRetry && !report.partialState.hasPossibleSideEffects)
        }
    for (kind in priority) {
        allowed.firstOrNull { it.kind == kind }?.let { return it }
    }
    return allowed.firstOrNull { it.primary } ?: allowed.firstOrNull()
}

/**
 * Lightweight Android-style pill/toast banner replacing giant error & rewind cards in chat.
 * Matte tonal surface, single accent dot, concise copy, at most one subtle action, zero modal sprawl.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatErrorToastPill(
    text: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    tone: HermesBadgeTone = HermesBadgeTone.Danger,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    actionTag: String? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val dotColor =
        when (tone) {
            HermesBadgeTone.Danger -> semantic.danger
            HermesBadgeTone.Warning -> semantic.warning
            HermesBadgeTone.Success -> semantic.success
            else -> scheme.primary
        }
    val shape = RoundedCornerShape(18.dp)
    val hasActions =
        (!secondaryActionLabel.isNullOrBlank() && onSecondaryAction != null) ||
            (!actionLabel.isNullOrBlank() && onAction != null)
    val wrapActions = LocalDensity.current.fontScale >= 1.35f && hasActions

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
                .heightIn(min = 42.dp)
                .clip(shape)
                .background(scheme.surfaceContainerHigh, shape)
                .border(0.75.dp, dotColor.copy(alpha = 0.35f), shape)
                .padding(start = 12.dp, end = if (onDismiss != null) 4.dp else 10.dp, top = 5.dp, bottom = 5.dp)
                .testTag("chat-error-toast-pill"),
        verticalArrangement = Arrangement.spacedBy(if (wrapActions) 4.dp else 0.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor, CircleShape),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge.tabular(),
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = if (wrapActions) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = scheme.onSurfaceVariant,
                        maxLines = if (wrapActions) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!wrapActions) {
                if (!secondaryActionLabel.isNullOrBlank() && onSecondaryAction != null) {
                    ToastPillInlineAction(
                        label = secondaryActionLabel,
                        emphasized = false,
                        onClick = onSecondaryAction,
                    )
                }
                if (!actionLabel.isNullOrBlank() && onAction != null) {
                    ToastPillInlineAction(
                        label = actionLabel,
                        emphasized = true,
                        modifier = if (actionTag != null) Modifier.testTag(actionTag) else Modifier,
                        onClick = onAction,
                    )
                }
            }
            if (onDismiss != null) {
                HermesIconButton(
                    icon = AppIconName.Close,
                    contentDescription = "关闭提示",
                    compact = true,
                    glyphSize = 16.dp,
                    tint = scheme.onSurfaceVariant,
                    onClick = onDismiss,
                )
            }
        }
        if (wrapActions) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(start = 15.dp, end = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (!secondaryActionLabel.isNullOrBlank() && onSecondaryAction != null) {
                    ToastPillInlineAction(
                        label = secondaryActionLabel,
                        emphasized = false,
                        onClick = onSecondaryAction,
                    )
                }
                if (!actionLabel.isNullOrBlank() && onAction != null) {
                    ToastPillInlineAction(
                        label = actionLabel,
                        emphasized = true,
                        modifier = if (actionTag != null) Modifier.testTag(actionTag) else Modifier,
                        onClick = onAction,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToastPillInlineAction(
    label: String,
    emphasized: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier =
            modifier
                .heightIn(min = 36.dp)
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { contentDescription = label }
                .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
            color = if (emphasized) scheme.primary else scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * De-cardified error recovery pill for chat (replaces the former giant diagnostic card).
 * Keeps live Retry-After countdown, armed retry cancellation, and one subtle contextual action.
 */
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
    failedDraftText: String? = null,
    onReturnDraftToComposer: ((String) -> Unit)? = null,
) {
    val tone = errorBadgeTone(report.category)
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
    val isArmed = armedTask?.status == ArmedRetryStatus.ARMED
    val primaryAction = remember(report) { selectPrimaryPillAction(report) }

    val headline = formatCompactErrorPillText(report, countdown?.compactCountdownText)
    val subtitle =
        when {
            isArmed -> "已预约恢复后重试一次"
            armedTask?.status == ArmedRetryStatus.EXECUTING -> "正在核对重试回执…"
            armedTask?.status == ArmedRetryStatus.INVALIDATED -> armedTask.invalidationReason?.labelZh
            report.partialState.hasPossibleSideEffects -> "部分操作可能已生效，请先核对"
            !failedDraftText.isNullOrBlank() && onReturnDraftToComposer == null -> "原稿已放回输入框"
            report.partialState.draftPreserved && report.category == ErrorRecoveryCategory.RATE_LIMIT -> "原稿已保留，未自动重发"
            else -> null
        }

    val resolvedActionLabel: String?
    val resolvedActionClick: (() -> Unit)?
    val resolvedActionTag: String?
    when {
        isArmed && onCancelArmedRetry != null && armedTask != null -> {
            resolvedActionLabel = "取消"
            resolvedActionClick = { onCancelArmedRetry(armedTask.taskId) }
            resolvedActionTag = "error-cancel-armed-retry"
        }
        !failedDraftText.isNullOrBlank() && onReturnDraftToComposer != null -> {
            resolvedActionLabel = "放回输入框"
            resolvedActionClick = { onReturnDraftToComposer(failedDraftText) }
            resolvedActionTag = "error-return-draft"
        }
        countdown != null && !countdown.isReady && report.retryPolicy.canArmAutoRetry && onArmRetryAfter != null -> {
            resolvedActionLabel = "恢复后重试"
            resolvedActionClick = onArmRetryAfter
            resolvedActionTag = "error-arm-retry-after"
        }
        primaryAction != null -> {
            resolvedActionLabel = compactErrorActionLabel(primaryAction.kind)
            resolvedActionClick = {
                if (primaryAction.kind == ErrorRecoveryActionKind.ARM_RETRY_AFTER && onArmRetryAfter != null) {
                    onArmRetryAfter()
                } else {
                    onAction(primaryAction)
                }
            }
            resolvedActionTag = "error-action:${primaryAction.kind.name}"
        }
        else -> {
            resolvedActionLabel = null
            resolvedActionClick = null
            resolvedActionTag = null
        }
    }

    ChatErrorToastPill(
        text = headline,
        subtitle = subtitle,
        tone = tone,
        actionLabel = resolvedActionLabel,
        onAction = resolvedActionClick,
        actionTag = resolvedActionTag,
        onDismiss = onDismiss,
        modifier = modifier.testTag("error-recovery-card:${report.category.name}"),
    )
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
