package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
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
import java.util.Locale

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

@StringRes
internal fun compactErrorPillTextRes(report: StructuredErrorReport): Int =
    when {
        report.interruptedDuringModelWait || report.title == "任务已中断" -> R.string.chat_misc_error_pill_interrupted
        report.category == ErrorRecoveryCategory.RATE_LIMIT || report.httpStatus == 429 ->
            R.string.chat_misc_error_pill_rate_limit
        report.category == ErrorRecoveryCategory.QUOTA -> R.string.chat_misc_error_pill_quota
        report.category == ErrorRecoveryCategory.AUTH -> R.string.chat_misc_error_pill_auth
        report.category == ErrorRecoveryCategory.BILLING_PAYMENT -> R.string.chat_misc_error_pill_billing
        report.category == ErrorRecoveryCategory.NETWORK -> R.string.chat_misc_error_pill_network
        report.category == ErrorRecoveryCategory.STREAM -> R.string.chat_misc_error_pill_stream
        report.category == ErrorRecoveryCategory.GATEWAY -> R.string.chat_misc_error_pill_gateway
        report.category == ErrorRecoveryCategory.MODEL -> R.string.chat_misc_error_pill_model
        report.category == ErrorRecoveryCategory.PROVIDER -> R.string.chat_misc_error_pill_provider
        report.category == ErrorRecoveryCategory.ENDPOINT -> R.string.chat_misc_error_pill_endpoint
        report.category == ErrorRecoveryCategory.PERMISSION -> R.string.chat_misc_error_pill_permission
        report.category == ErrorRecoveryCategory.DISK -> R.string.chat_misc_error_pill_disk
        report.category == ErrorRecoveryCategory.TOOL -> R.string.chat_misc_error_pill_tool
        report.category == ErrorRecoveryCategory.LOCAL_RUNTIME -> R.string.chat_misc_error_pill_local_runtime
        report.category == ErrorRecoveryCategory.ACCOUNT -> R.string.chat_misc_error_pill_account
        else -> R.string.chat_misc_error_pill_send_failed
    }

internal fun formatCompactErrorPillText(
    report: StructuredErrorReport,
    resources: Resources,
    countdownText: String? = null,
): String {
    val base = resources.getString(compactErrorPillTextRes(report))
    return if (countdownText.isNullOrBlank()) base else "$base · $countdownText"
}

@StringRes
internal fun compactErrorActionLabelRes(kind: ErrorRecoveryActionKind): Int =
    when (kind) {
        ErrorRecoveryActionKind.SWITCH_MODEL -> R.string.chat_misc_error_action_switch_model
        ErrorRecoveryActionKind.SWITCH_PROVIDER -> R.string.chat_misc_error_action_switch_provider
        ErrorRecoveryActionKind.RELOGIN -> R.string.chat_misc_error_action_relogin
        ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA -> R.string.chat_misc_error_action_open_quota
        ErrorRecoveryActionKind.RECONNECT -> R.string.chat_misc_error_action_reconnect
        ErrorRecoveryActionKind.RETRY_IN_PLACE -> R.string.parity_action_retry
        ErrorRecoveryActionKind.ARM_RETRY_AFTER -> R.string.chat_misc_error_action_arm_retry_after
        ErrorRecoveryActionKind.CANCEL_ARMED_RETRY -> R.string.chat_misc_error_action_cancel_armed_retry
        ErrorRecoveryActionKind.RECOVER_DRAFT -> R.string.chat_misc_error_action_recover_draft
        ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS -> R.string.chat_misc_error_action_inspect_status
        ErrorRecoveryActionKind.COMPACT_CONTEXT -> R.string.chat_misc_error_action_compact
        ErrorRecoveryActionKind.OPEN_ENDPOINT_SETTINGS -> R.string.chat_misc_error_action_check_config
        ErrorRecoveryActionKind.RESTART_LOCAL_RUNTIME -> R.string.chat_misc_error_action_restart_service
        ErrorRecoveryActionKind.FREE_STORAGE -> R.string.chat_misc_error_action_view_storage
        ErrorRecoveryActionKind.OPEN_PERMISSIONS_OR_GRANTS -> R.string.chat_misc_error_action_open_grants
        ErrorRecoveryActionKind.START_NEW_CHAT -> R.string.chat_misc_error_action_new_chat
        ErrorRecoveryActionKind.OPEN_LOGS -> R.string.chat_misc_error_action_view_logs
        ErrorRecoveryActionKind.RUN_DOCTOR -> R.string.chat_misc_error_action_diagnose
    }

internal fun compactErrorActionLabel(
    kind: ErrorRecoveryActionKind,
    resources: Resources,
): String = resources.getString(compactErrorActionLabelRes(kind))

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
    if (report.partialState.hasPossibleSideEffects) {
        allowed.firstOrNull { it.kind == ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS }?.let { return it }
    }
    for (kind in priority) {
        allowed.firstOrNull { it.kind == kind }?.let { return it }
    }
    return allowed.firstOrNull { it.primary } ?: allowed.firstOrNull()
}

@StringRes
internal fun retryInvalidationReasonLabelRes(reason: RetryInvalidationReason): Int =
    when (reason) {
        RetryInvalidationReason.SESSION_SWITCHED -> R.string.chat_misc_retry_invalidated_session_switched
        RetryInvalidationReason.NETWORK_CHANGED -> R.string.chat_misc_retry_invalidated_network_changed
        RetryInvalidationReason.PROCESS_RESTARTED -> R.string.chat_misc_retry_invalidated_process_restarted
        RetryInvalidationReason.EXPIRED_AFTER_RESTART -> R.string.chat_misc_retry_invalidated_expired_after_restart
        RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED -> R.string.chat_misc_retry_invalidated_permission_revoked
        RetryInvalidationReason.ACCOUNT_SWITCHED -> R.string.chat_misc_retry_invalidated_account_switched
        RetryInvalidationReason.SERVER_SWITCHED -> R.string.chat_misc_retry_invalidated_server_switched
        RetryInvalidationReason.AUTH_CHANGED -> R.string.chat_misc_retry_invalidated_auth_changed
        RetryInvalidationReason.SUPERSEDED_BY_NEW_USER_INPUT -> R.string.chat_misc_retry_invalidated_superseded
        RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS -> R.string.chat_misc_retry_invalidated_already_applied
        RetryInvalidationReason.DUPLICATE_IDEMPOTENCY_KEY -> R.string.chat_misc_retry_invalidated_duplicate_key
        RetryInvalidationReason.SESSION_DELETED_OR_ARCHIVED -> R.string.chat_misc_retry_invalidated_session_gone
        RetryInvalidationReason.POLICY_DISALLOWED -> R.string.chat_misc_retry_invalidated_policy_disallowed
    }

internal fun HermesLocale.matchesLocalizedContext(
    localizedContext: Context,
    baseContext: Context,
): Boolean {
    val locales = localizedContext.resources.configuration?.locales ?: return false
    if (locales.size() != 1) return false
    val actual = locales.get(0) ?: return false
    val expected =
        if (this == HermesLocale.SYSTEM) {
            val baseLocales = baseContext.resources.configuration?.locales
            val primary =
                if (baseLocales != null && !baseLocales.isEmpty) {
                    baseLocales.get(0) ?: Locale.ENGLISH
                } else {
                    Locale.getDefault() ?: Locale.ENGLISH
                }
            val mapped = resolveHermesLocale(primary.toLanguageTag())
            if (mapped == HermesLocale.SYSTEM) primary else mapped.pinnedResourceLocale()
        } else {
            pinnedResourceLocale()
        }
    return actual.toLanguageTag() == expected.toLanguageTag()
}

@Composable
internal fun rememberActiveLocalizedResources(): Resources {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val configuration = LocalConfiguration.current
    val localizedContext = LocalLocalizedContext.current
    return remember(localizedContext, context, locale, configuration) {
        if (localizedContext != null && locale.matchesLocalizedContext(localizedContext, context)) {
            localizedContext.resources
        } else {
            context.forHermesLocale(locale).resources
        }
    }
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
    val localizedResources = rememberActiveLocalizedResources()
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
                    contentDescription = localizedResources.getString(R.string.chat_misc_error_dismiss_notice),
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

    val localizedResources = rememberActiveLocalizedResources()
    val headline = formatCompactErrorPillText(report, localizedResources, countdown?.compactCountdownText)
    val subtitle =
        when {
            isArmed -> localizedResources.getString(R.string.chat_misc_error_subtitle_armed)
            armedTask?.status == ArmedRetryStatus.EXECUTING ->
                localizedResources.getString(R.string.chat_misc_error_subtitle_executing)
            armedTask?.status == ArmedRetryStatus.INVALIDATED ->
                armedTask.invalidationReason?.let { localizedResources.getString(retryInvalidationReasonLabelRes(it)) }
            report.partialState.hasPossibleSideEffects ->
                localizedResources.getString(R.string.chat_misc_error_subtitle_partial_side_effects)
            !failedDraftText.isNullOrBlank() && onReturnDraftToComposer == null ->
                localizedResources.getString(R.string.chat_misc_error_subtitle_draft_returned)
            report.partialState.draftPreserved && report.category == ErrorRecoveryCategory.RATE_LIMIT ->
                localizedResources.getString(R.string.chat_misc_error_subtitle_draft_preserved_rate_limit)
            else -> null
        }

    val resolvedActionLabel: String?
    val resolvedActionClick: (() -> Unit)?
    val resolvedActionTag: String?
    when {
        isArmed && onCancelArmedRetry != null && armedTask != null -> {
            resolvedActionLabel = localizedResources.getString(R.string.parity_action_cancel)
            resolvedActionClick = { onCancelArmedRetry(armedTask.taskId) }
            resolvedActionTag = "error-cancel-armed-retry"
        }
        !failedDraftText.isNullOrBlank() && onReturnDraftToComposer != null -> {
            resolvedActionLabel = localizedResources.getString(R.string.chat_misc_error_action_recover_draft)
            resolvedActionClick = { onReturnDraftToComposer(failedDraftText) }
            resolvedActionTag = "error-return-draft"
        }
        countdown != null && !countdown.isReady && report.retryPolicy.canArmAutoRetry && onArmRetryAfter != null -> {
            resolvedActionLabel = localizedResources.getString(R.string.chat_misc_error_action_arm_retry_after)
            resolvedActionClick = onArmRetryAfter
            resolvedActionTag = "error-arm-retry-after"
        }
        primaryAction != null -> {
            resolvedActionLabel = compactErrorActionLabel(primaryAction.kind, localizedResources)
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
