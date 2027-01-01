package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import java.math.BigDecimal
import java.util.Locale
import kotlin.math.ceil

@Immutable
internal data class AccountPlanUiState(
    val overview: AccountPlanOverview = AccountPlanOverview(),
    val accountDisplayName: String? = null,
    val accountEmail: String? = null,
    val serverUserId: String? = null,
    val serverLabel: String? = null,
    val loading: Boolean = false,
    val initialized: Boolean = false,
    val busyAction: String? = null,
    val activeChargeStatus: BillingChargeStatusResult? = null,
    val lastError: BillingEnvelopeError? = null,
    val notice: String? = null,
    val botKey: String? = null,
    val subscriptionRefreshFailed: Boolean = false,
    val billingRefreshFailed: Boolean = false,
)

internal interface AccountPlanActions {
    suspend fun refresh(): Result<Unit>

    suspend fun openPortalInBrowser(url: HttpUrl): Result<Unit>

    suspend fun signInNous(): Result<Unit>

    suspend fun signOutCurrentServer(): Result<Unit>

    suspend fun reconnectNous(): Result<Unit>

    suspend fun previewTierChange(tierId: String): Result<SubscriptionPreviewResult>

    suspend fun confirmTierUpgrade(
        tierId: String,
        idempotencyKey: String,
    ): Result<SubscriptionUpgradeResult>

    suspend fun scheduleTierChange(
        tierId: String?,
        cancel: Boolean,
    ): Result<BillingMutationResult>

    suspend fun resumeSubscription(): Result<BillingMutationResult>

    suspend fun startTopUp(
        amountUsd: Double,
        idempotencyKey: String,
    ): Result<BillingChargeResult>

    suspend fun pollCharge(chargeId: String): Result<BillingChargeStatusResult>

    suspend fun updateAutoReload(
        enabled: Boolean,
        thresholdUsd: Double?,
        topUpAmountUsd: Double?,
    ): Result<BillingMutationResult>

    suspend fun updateKeepGoingOnCredits(enabled: Boolean): Result<BillingMutationResult>

    suspend fun requestStepUp(onVerification: (BillingStepUpVerification) -> Unit = {}): Result<BillingStepUpResult>

    suspend fun provisionOrClaimFreeTier(): Result<FreeTierStatusSnapshot>
}

internal enum class AccountPlanOperationKind {
    READ,
    WRITE,
}

internal sealed interface AccountPlanOperation {
    val kind: AccountPlanOperationKind
    val targetKey: String

    data object Refresh : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "refresh"
    }

    data class PreviewTier(
        val tierId: String,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "preview:$tierId"
    }

    data class PollCharge(
        val chargeId: String,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "poll_charge:$chargeId"
    }

    data class OpenPortal(
        val rawUrl: String?,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "portal:${rawUrl.orEmpty()}"
    }

    data object ReconnectNous : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "reconnect_nous"
    }

    data object SignInNous : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "sign_in_nous"
    }

    data object RequestStepUp : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "step_up"
    }

    data class TopUp(
        val amountUsd: Double,
        val idempotencyKey: String,
        val subject: BillingSubjectIdentity? = null,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = String.format(Locale.ROOT, "charge:%.2f", amountUsd)
    }

    data class UpgradeTier(
        val tierId: String,
        val idempotencyKey: String,
        val subject: BillingSubjectIdentity? = null,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = "upgrade:$tierId"
    }

    data class ScheduleTierChange(
        val tierId: String?,
        val cancel: Boolean,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = "schedule:${tierId.orEmpty()}:$cancel"
    }

    data object ResumeSubscription : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = "resume_subscription"
    }

    data class UpdateAutoReload(
        val enabled: Boolean,
        val thresholdUsd: Double?,
        val topUpAmountUsd: Double?,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = "auto_reload:$enabled:${thresholdUsd ?: ""}:${topUpAmountUsd ?: ""}"
    }

    data class UpdateKeepGoing(
        val enabled: Boolean,
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = "keep_going:$enabled"
    }

    data object ProvisionFreeTier : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = "provision_free_tier"
    }

    data object SignOutCurrentServer : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = "sign_out_current_server"
    }
}

internal sealed interface BoundRetryAction {
    data object None : BoundRetryAction

    data class RetryRead(
        val operation: AccountPlanOperation,
    ) : BoundRetryAction {
        init {
            require(operation.kind == AccountPlanOperationKind.READ)
        }
    }

    data class SafeRetryIdempotentWrite(
        val operation: AccountPlanOperation,
    ) : BoundRetryAction {
        init {
            require(operation is AccountPlanOperation.TopUp || operation is AccountPlanOperation.UpgradeTier)
        }
    }

    data class VerifyReconcile(
        val originalWrite: AccountPlanOperation,
        val verifyOperation: AccountPlanOperation,
    ) : BoundRetryAction {
        init {
            require(verifyOperation.kind == AccountPlanOperationKind.READ)
        }
    }
}

internal data class BoundBillingError(
    val operationId: Long,
    val operation: AccountPlanOperation,
    val error: BillingEnvelopeError,
    val retryAction: BoundRetryAction,
    val retryAtElapsedMs: Long? = null,
) {
    val isSafeIdempotentWriteRetry: Boolean
        get() = retryAction is BoundRetryAction.SafeRetryIdempotentWrite

    val requiresVerification: Boolean
        get() = retryAction is BoundRetryAction.VerifyReconcile || error.policy.ambiguousMidPoll
}

private const val MAX_RETRY_AFTER_SECONDS: Double = 86_400.0

internal fun computeRetryAtElapsedMs(
    error: BillingEnvelopeError,
    nowMs: Long,
): Long? {
    val seconds = error.retryAfterSeconds ?: return null
    if (!seconds.isFinite() || seconds <= 0.0) return null
    val clamped = seconds.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
    return nowMs + ceil(clamped * 1000.0).toLong()
}

internal fun pendingPortalChargeId(charge: BillingChargeStatusResult?): String? =
    charge?.takeIf { !isTerminalChargeStatus(it.status) }?.chargeId

internal fun retryButtonLabel(boundError: BoundBillingError): String? =
    when (val action = boundError.retryAction) {
        is BoundRetryAction.SafeRetryIdempotentWrite -> "使用原请求重试"
        is BoundRetryAction.VerifyReconcile ->
            if (action.verifyOperation is AccountPlanOperation.PollCharge) "查询充值状态" else "查看账单状态"
        is BoundRetryAction.RetryRead ->
            if (boundError.error.code == "account_verification_refresh_failed") "刷新核对当前账号" else "重试"
        BoundRetryAction.None -> null
    }

@Immutable
internal data class BillingSubjectIdentity(
    val serverLabel: String?,
    val serverUserId: String?,
    val orgId: String?,
    val orgName: String?,
    val accountKey: String? = null,
    val botKey: String? = null,
) {
    fun storageKey(): String {
        val cleanServerLabel = serverLabel?.trim().orEmpty()
        val cleanServerUserId = serverUserId?.trim().orEmpty()
        val cleanOrgId = orgId?.trim().orEmpty()
        // Omit mutable org display name when stable orgId is known so renames preserve pending orders.
        val cleanOrgName = if (cleanOrgId.isNotEmpty()) "" else orgName?.trim().orEmpty()
        val cleanAccountKey = accountKey?.trim().orEmpty()
        val cleanBotKey = botKey?.trim().orEmpty()
        val parts =
            if (cleanAccountKey.isEmpty() && cleanBotKey.isEmpty()) {
                listOf(cleanServerLabel, cleanServerUserId, cleanOrgId, cleanOrgName)
            } else {
                listOf(cleanServerLabel, cleanServerUserId, cleanOrgId, cleanOrgName, cleanAccountKey, cleanBotKey)
            }
        return parts
            .joinToString("\u001f")
            .takeIf { it.any { ch -> ch != '\u001f' } }
            .orEmpty()
    }

    fun sameSubjectAs(other: BillingSubjectIdentity?): Boolean {
        if (other == null) return false
        val selfKey = storageKey()
        val otherKey = other.storageKey()
        if (selfKey.isNotEmpty() || otherKey.isNotEmpty()) return selfKey == otherKey
        return this == other
    }
}

internal fun AccountPlanUiState.billingSubjectIdentity(): BillingSubjectIdentity {
    val cleanServerLabel = serverLabel?.trim()?.takeIf(String::isNotEmpty)
    val cleanServerUserId = serverUserId?.trim()?.takeIf(String::isNotEmpty)
    val subOrgId =
        overview.subscription
            ?.orgId
            ?.trim()
            ?.takeIf(String::isNotEmpty)
    val subOrgName =
        overview.subscription
            ?.orgName
            ?.trim()
            ?.takeIf(String::isNotEmpty)
    val billingOrgName =
        overview.billing
            ?.orgName
            ?.trim()
            ?.takeIf(String::isNotEmpty)
    // Prefer authoritative subscription orgName alongside orgId so a conflicting bill/org name never mixes (#1160).
    val cleanOrgId = subOrgId
    val cleanOrgName =
        if (subOrgId != null && subOrgName != null) {
            subOrgName
        } else {
            billingOrgName ?: subOrgName
        }
    val allFourBlank =
        cleanServerLabel == null && cleanServerUserId == null && cleanOrgId == null && cleanOrgName == null
    val fallbackAccountKey =
        if (allFourBlank) {
            accountEmail?.trim()?.takeIf(String::isNotEmpty)
                ?: accountDisplayName?.trim()?.takeIf(String::isNotEmpty)
                ?: overview.billing
                    ?.orgSlug
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
        } else {
            null
        }
    return BillingSubjectIdentity(
        serverLabel = cleanServerLabel,
        serverUserId = cleanServerUserId,
        orgId = cleanOrgId,
        orgName = cleanOrgName,
        accountKey = fallbackAccountKey,
        botKey = botKey?.trim()?.takeIf(String::isNotEmpty),
    )
}

internal fun resolveEffectiveBillingUsage(overview: AccountPlanOverview): BillingUsageModel {
    var merged = overview.usage
    val billing = overview.billing
    val subscription = overview.subscription
    if (billing != null && billing.ok && billing.loggedIn != false) {
        merged = mergeBillingUsageModels(merged, billing.usage)
    }
    val subMatchesBillingOrg =
        billing == null ||
            billing.orgName.isNullOrBlank() ||
            subscription?.orgName.isNullOrBlank() ||
            billing.orgName.equals(subscription?.orgName, ignoreCase = true)
    if (subscription != null && subscription.ok && subscription.loggedIn != false && subMatchesBillingOrg) {
        merged = mergeBillingUsageModels(merged, subscription.usage)
    }
    return merged
}

internal fun isFormalPersonalFreeFirstSubscribe(
    subscription: SubscriptionStateSnapshot?,
    isAnonymousFreeTier: Boolean = false,
): Boolean {
    if (isAnonymousFreeTier || subscription == null || !subscription.ok) return false
    if (subscription.loggedIn != true) return false
    if (subscription.canChangePlan != true) return false
    if (subscription.context.equals("team", ignoreCase = true)) return false
    if (subscription.paidPlan == true) return false
    if (!subscription.currentTierId.isNullOrBlank()) return false
    return subscription.tiers.none { it.isCurrent }
}

internal fun buildManageSubscriptionSubscribeUrl(
    subscription: SubscriptionStateSnapshot?,
    tierId: String,
    fallbackPortalBaseUrl: String? = null,
): HttpUrl? {
    val cleanTierId = tierId.trim().takeIf { it.isNotEmpty() && it.none(Char::isISOControl) } ?: return null
    val rawBase =
        subscription?.portalUrl?.takeIf(String::isNotBlank)
            ?: fallbackPortalBaseUrl?.takeIf(String::isNotBlank)
            ?: DEFAULT_NOUS_PORTAL_BASE_URL
    val base = safeBillingPortalUrl(rawBase) ?: return null
    val builder =
        base
            .newBuilder()
            .encodedPath("/manage-subscription")
            .query(null)
            .fragment(null)
    subscription?.orgId?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }?.let { orgId ->
        builder.addQueryParameter("org_id", orgId)
    }
    builder.addQueryParameter("plan", cleanTierId)
    return builder.build()
}

@Immutable
internal data class PendingPortalReturnTarget(
    val subject: BillingSubjectIdentity,
    val tierId: String? = null,
    val chargeId: String? = null,
)

/**
 * Mirrors PhoneControlReturn: only a browser trip that actually launched and left the app can
 * trigger ONE merged read-only verification on return to the exact same instance/account/org.
 */
internal class BillingPortalReturn {
    private var pendingTarget: PendingPortalReturnTarget? = null
    private var paused = false

    val currentTarget: PendingPortalReturnTarget?
        get() = pendingTarget

    fun clear() {
        pendingTarget = null
        paused = false
    }

    fun begin(target: PendingPortalReturnTarget) {
        pendingTarget = target
        paused = false
    }

    fun onPause() {
        if (pendingTarget != null) paused = true
    }

    fun consumeOnResume(currentSubject: BillingSubjectIdentity): PendingPortalReturnTarget? {
        val target = pendingTarget ?: return null
        if (!target.subject.sameSubjectAs(currentSubject)) {
            clear()
            return null
        }
        if (!paused) return null
        clear()
        return target
    }
}

@Immutable
internal data class PendingResumeVerification(
    val subject: BillingSubjectIdentity,
    val originalTierId: String,
    val pendingKind: String,
    val pendingTargetTierId: String?,
    val pendingTargetTierName: String?,
    val confirmed: Boolean = false,
)

internal enum class ResumeVerificationOutcome {
    CONFIRMED,
    STILL_PENDING,
    SUBJECT_MISMATCH,
    UNCONFIRMED,
}

internal fun verifyResumeSubscriptionState(
    pending: PendingResumeVerification,
    observedSubject: BillingSubjectIdentity,
    subscription: SubscriptionStateSnapshot?,
): ResumeVerificationOutcome {
    if (!pending.subject.sameSubjectAs(observedSubject)) {
        return ResumeVerificationOutcome.SUBJECT_MISMATCH
    }
    if (subscription == null || !subscription.ok || subscription.error != null || subscription.loggedIn != true) {
        return ResumeVerificationOutcome.UNCONFIRMED
    }
    val observedOrgId = subscription.orgId?.trim()?.takeIf(String::isNotEmpty)
    val observedOrgName = subscription.orgName?.trim()?.takeIf(String::isNotEmpty)
    if (pending.subject.orgId != null && observedOrgId != pending.subject.orgId) {
        return ResumeVerificationOutcome.SUBJECT_MISMATCH
    }
    if (pending.subject.orgId == null && pending.subject.orgName != null && observedOrgName != pending.subject.orgName) {
        return ResumeVerificationOutcome.SUBJECT_MISMATCH
    }
    if (subscription.currentTierId?.trim()?.takeIf(String::isNotEmpty) != pending.originalTierId) {
        return ResumeVerificationOutcome.UNCONFIRMED
    }
    if (subscription.cancelAtPeriodEnd == true) {
        return ResumeVerificationOutcome.STILL_PENDING
    }
    if (subscription.cancelAtPeriodEnd != false) {
        return ResumeVerificationOutcome.UNCONFIRMED
    }
    val kind = pending.pendingKind.trim().lowercase()
    when (kind) {
        "downgrade" -> {
            if (subscription.hasPendingDowngrade == true || subscription.pendingChange != null) {
                return ResumeVerificationOutcome.STILL_PENDING
            }
            if (subscription.hasPendingDowngrade != false) {
                return ResumeVerificationOutcome.UNCONFIRMED
            }
        }
        "cancellation" -> {
            if (subscription.hasPendingDowngrade == true || subscription.pendingChange != null) {
                return ResumeVerificationOutcome.STILL_PENDING
            }
        }
        else -> {
            if (subscription.hasPendingDowngrade == true || subscription.pendingChange != null) {
                return ResumeVerificationOutcome.STILL_PENDING
            }
            if (subscription.hasPendingDowngrade == null) {
                return ResumeVerificationOutcome.UNCONFIRMED
            }
        }
    }
    return ResumeVerificationOutcome.CONFIRMED
}

@Immutable
internal data class ResumeSubscriptionConfirmationTarget(
    val currentTierId: String?,
    val currentTierName: String,
    val currentTierPriceDisplay: String?,
    val pendingKind: String,
    val pendingTargetTierId: String?,
    val pendingTargetTierName: String?,
    val effectiveAt: String?,
    val subject: BillingSubjectIdentity = BillingSubjectIdentity(null, null, null, null),
)

internal fun buildResumeSubscriptionTarget(
    subscription: SubscriptionStateSnapshot?,
    subject: BillingSubjectIdentity =
        BillingSubjectIdentity(
            serverLabel = null,
            serverUserId = null,
            orgId = subscription?.orgId?.trim()?.takeIf(String::isNotEmpty),
            orgName = subscription?.orgName?.trim()?.takeIf(String::isNotEmpty),
        ),
): ResumeSubscriptionConfirmationTarget? {
    if (subscription == null || !subscription.ok) return null
    val pending = subscription.pendingChange ?: return null
    if (subscription.canChangePlan == false) return null
    if (subscription.context.equals("team", ignoreCase = true)) return null
    val currentTier =
        subscription.tiers.firstOrNull {
            it.isCurrent || (subscription.currentTierId != null && it.id == subscription.currentTierId)
        }
    val currentTierName =
        subscription.currentTierName?.takeIf(String::isNotBlank)
            ?: currentTier?.name?.takeIf(String::isNotBlank)
            ?: subscription.currentTierId?.takeIf(String::isNotBlank)
            ?: "当前方案"
    return ResumeSubscriptionConfirmationTarget(
        currentTierId = subscription.currentTierId ?: currentTier?.id,
        currentTierName = currentTierName,
        currentTierPriceDisplay = currentTier?.priceDisplay?.takeIf(String::isNotBlank),
        pendingKind = pending.kind,
        pendingTargetTierId = pending.targetTierId,
        pendingTargetTierName = pending.targetTierName?.takeIf(String::isNotBlank),
        effectiveAt = pending.effectiveAt?.takeIf(String::isNotBlank),
        subject = subject,
    )
}

internal fun pendingChangeBannerTitle(pending: PendingSubscriptionChange): String =
    when {
        pending.kind.equals("cancellation", ignoreCase = true) -> "已预约周期末取消订阅"
        !pending.targetTierName.isNullOrBlank() -> "已预约周期末切换至 ${pending.targetTierName}"
        else -> "已预约周期末方案变更"
    }

internal fun pendingChangeActionLabel(pending: PendingSubscriptionChange): String =
    when {
        pending.kind.equals("cancellation", ignoreCase = true) -> "恢复自动续费"
        pending.kind.equals("downgrade", ignoreCase = true) -> "取消预约降级"
        !pending.targetTierName.isNullOrBlank() -> "取消预约切换"
        else -> "恢复当前方案续费"
    }

internal fun resumeSubscriptionDialogTitle(target: ResumeSubscriptionConfirmationTarget): String =
    when {
        target.pendingKind.equals("cancellation", ignoreCase = true) -> "恢复当前方案自动续费？"
        target.pendingKind.equals("downgrade", ignoreCase = true) -> "取消预约降级并保留当前方案？"
        else -> "取消预约变更并恢复自动续费？"
    }

internal fun resumeSubscriptionImpact(target: ResumeSubscriptionConfirmationTarget): String {
    val tierDesc =
        if (target.currentTierPriceDisplay != null) {
            "${target.currentTierName}（${target.currentTierPriceDisplay}）"
        } else {
            target.currentTierName
        }
    val effectiveDesc = target.effectiveAt?.let { "（原定生效时间：${taskTimestamp(it)}）" }.orEmpty()
    return when {
        target.pendingKind.equals("cancellation", ignoreCase = true) ->
            "当前方案：$tierDesc。将取消已预约的周期末取消订阅$effectiveDesc。今天不会立即扣费，但会恢复后续账单周期按当前方案自动续费扣款。"
        target.pendingTargetTierName != null ->
            "当前方案：$tierDesc。将取消已预约切换至 ${target.pendingTargetTierName}$effectiveDesc。" +
                "今天不会立即扣费，但后续账单周期将继续按当前方案自动续费扣款，不再按原预约切换。"
        else ->
            "当前方案：$tierDesc。将取消已预约的周期末方案变更$effectiveDesc。" +
                "今天不会立即扣费，但后续账单周期将继续按当前方案自动续费扣款，不再按原预约切换。"
    }
}

internal enum class SubscriptionUpgradeOutcomeKind {
    COMPLETED,
    ALREADY_ON_TIER,
    REQUIRES_ACTION,
    PAYMENT_FAILED,
    UNCONFIRMED,
}

@Immutable
internal data class SubscriptionUpgradeReceipt(
    val outcome: SubscriptionUpgradeOutcomeKind,
    val targetTierId: String,
    val targetTierName: String?,
    val status: String?,
    val reason: String?,
    val recoveryUrl: String?,
    val message: String,
    val confirmedBySubscriptionState: Boolean = false,
    val subject: BillingSubjectIdentity? = null,
)

internal fun classifySubscriptionUpgradeResult(
    tierId: String,
    res: SubscriptionUpgradeResult,
): SubscriptionUpgradeReceipt {
    val reason =
        res.reason
            ?.trim()
            ?.lowercase()
            ?.takeIf(String::isNotEmpty)
    val status =
        res.status
            ?.trim()
            ?.lowercase()
            ?.takeIf(String::isNotEmpty)
    val label = res.targetTierName?.takeIf(String::isNotBlank) ?: tierId
    val outcome =
        when (reason) {
            "authentication_required", "subscription_payment_intent_requires_action" ->
                SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION
            "card_declined", "payment_method_expired", "processing_error" ->
                SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED
            else ->
                when (status) {
                    "already_on_tier" -> SubscriptionUpgradeOutcomeKind.ALREADY_ON_TIER
                    "upgraded", "completed" -> SubscriptionUpgradeOutcomeKind.COMPLETED
                    "requires_action" -> SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION
                    "payment_failed" -> SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED
                    else -> SubscriptionUpgradeOutcomeKind.UNCONFIRMED
                }
        }
    val message =
        when (outcome) {
            SubscriptionUpgradeOutcomeKind.COMPLETED -> "已提交升级至 $label，正在核对最新订阅状态"
            SubscriptionUpgradeOutcomeKind.ALREADY_ON_TIER -> "当前已处于 $label 方案"
            SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION -> "升级至 $label 需要完成验证，请前往 Portal 处理"
            SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED -> localizeChargeFailureReason(reason)
            SubscriptionUpgradeOutcomeKind.UNCONFIRMED -> "升级结果尚未确认，请先刷新核对当前方案状态"
        }
    return SubscriptionUpgradeReceipt(
        outcome = outcome,
        targetTierId = tierId,
        targetTierName = res.targetTierName,
        status = status,
        reason = reason,
        recoveryUrl = res.recoveryUrl,
        message = message,
        confirmedBySubscriptionState = outcome == SubscriptionUpgradeOutcomeKind.ALREADY_ON_TIER,
    )
}

internal fun isChargeSettledStatus(raw: String?): Boolean =
    raw?.trim()?.lowercase() in setOf("settled", "succeeded", "paid", "complete", "completed")

internal fun isChargeFailedStatus(raw: String?): Boolean = raw?.trim()?.lowercase() in setOf("failed", "error", "canceled", "cancelled")

internal fun isTerminalChargeStatus(raw: String?): Boolean = isChargeSettledStatus(raw) || isChargeFailedStatus(raw)

internal fun localizeChargeFailureReason(reason: String?): String =
    when (reason?.trim()?.lowercase()) {
        "authentication_required", "subscription_payment_intent_requires_action" ->
            "支付需要进一步身份验证，请前往 Nous Portal 完成验证"
        "payment_method_expired" -> "支付方式已过期，请前往 Nous Portal 更新"
        "card_declined" -> "银行卡拒付，请前往 Nous Portal 检查或更换支付方式"
        "processing_error" -> "支付处理异常，请前往 Nous Portal 核对后重试"
        else -> "扣款未成功，请前往 Nous Portal 检查账单与支付方式"
    }

private fun formatPaymentResolutionSuffix(resolvedVia: String?): String =
    when (resolvedVia?.trim()) {
        "subPin" -> "（订阅绑定）"
        "customerDefault" -> "（账户默认）"
        "autoRefill" -> "（自动充值）"
        else -> ""
    }

internal fun formatPaymentMethodLabel(pm: BillingPaymentMethodSummary?): String =
    when (pm?.kind) {
        null -> "可在 Nous Portal 查看或管理支付方式"
        BillingPaymentMethodKind.LINK -> {
            val base = if (!pm.email.isNullOrBlank()) "支付方式: Link · ${pm.email}" else "支付方式: Link"
            base + formatPaymentResolutionSuffix(pm.resolvedVia)
        }
        BillingPaymentMethodKind.CARD -> {
            val prov = formatPaymentResolutionSuffix(pm.resolvedVia)
            if (!pm.last4.isNullOrBlank()) {
                val walletPrefix =
                    pm.wallet
                        ?.takeIf(String::isNotBlank)
                        ?.let { "$it · " }
                        .orEmpty()
                "支付方式: $walletPrefix${pm.brand ?: "银行卡"} •••• ${pm.last4}$prov"
            } else {
                "支付方式: ${pm.display ?: pm.brand ?: "银行卡"}$prov"
            }
        }
        BillingPaymentMethodKind.UNKNOWN -> "支付方式: ${pm.rawKind ?: "已绑定支付方式"}"
        BillingPaymentMethodKind.NONE -> "尚未绑定支付方式（需在 Nous Portal 添加）"
    }

internal data class BillingChargeCapability(
    val canChargeInApp: Boolean,
    val reason: String? = null,
)

internal fun resolveBillingChargeCapability(billing: BillingStateSnapshot?): BillingChargeCapability {
    if (billing == null || !billing.ok) {
        return BillingChargeCapability(false, "账单状态尚未就绪，暂不可发起应用内扣费")
    }
    if (billing.freeTierAccount) {
        return BillingChargeCapability(false, "免费体验账号不支持应用内充值，请先登录正式 Nous 账号")
    }
    if (billing.loggedIn == false) {
        return BillingChargeCapability(false, "尚未登录 Nous 账号，无法发起应用内扣费")
    }
    val serverAllows =
        billing.canCharge
            ?: when {
                billing.canChangePlan != null && billing.cliBillingEnabled != null ->
                    billing.canChangePlan && billing.cliBillingEnabled
                billing.isAdmin != null && billing.cliBillingEnabled != null ->
                    billing.isAdmin && billing.cliBillingEnabled
                else -> false
            }
    if (!serverAllows) {
        val reason =
            when {
                billing.canChangePlan == false || billing.isAdmin == false ->
                    "当前组织角色无权发起应用内扣费，请前往 Nous Portal 处理"
                billing.cliBillingEnabled == false ->
                    "尚未开启远程扣费授权，请前往 Nous Portal 开启"
                else ->
                    "当前暂不可发起应用内扣费，请前往 Nous Portal 处理"
            }
        return BillingChargeCapability(false, reason)
    }
    if (billing.paymentMethod?.kind == BillingPaymentMethodKind.NONE) {
        return BillingChargeCapability(false, "尚未绑定支付方式，请前往 Nous Portal 添加")
    }
    return BillingChargeCapability(true, null)
}

internal data class ChargeAmountPreset(
    val amountUsd: Double,
    val display: String,
)

private fun formatUsdDisplay(value: Double): String =
    if (value % 1.0 == 0.0) {
        "$${value.toLong()}"
    } else {
        String.format(Locale.ROOT, "$%.2f", value)
    }

internal fun resolveSelectableChargePresets(billing: BillingStateSnapshot?): List<ChargeAmountPreset> {
    val minUsd = billing?.minChargeUsd
    val maxUsd = billing?.maxChargeUsd
    val serverPresets = billing?.chargePresetsUsd.orEmpty()
    val serverDisplays = billing?.chargePresetsDisplay.orEmpty()
    val candidates =
        if (serverPresets.isNotEmpty()) {
            serverPresets.mapIndexed { idx, amount ->
                val display = serverDisplays.getOrNull(idx)?.takeIf(String::isNotBlank) ?: formatUsdDisplay(amount)
                ChargeAmountPreset(amountUsd = amount, display = display)
            }
        } else {
            listOf(10.0, 25.0, 50.0, 100.0).map { ChargeAmountPreset(it, formatUsdDisplay(it)) }
        }
    return candidates.filter { preset ->
        (minUsd == null || preset.amountUsd >= minUsd) &&
            (maxUsd == null || preset.amountUsd <= maxUsd)
    }
}

private val TOP_UP_AMOUNT_REGEX = Regex("^\\d+(\\.\\d{1,2})?$")

internal data class TopUpAmountValidation(
    val validAmountUsd: Double? = null,
    val error: String? = null,
)

internal fun validateTopUpAmount(
    raw: String,
    minUsd: Double?,
    maxUsd: Double?,
): TopUpAmountValidation {
    val cleaned = raw.trim().replace(" ", "").removePrefix("$")
    if (!TOP_UP_AMOUNT_REGEX.matches(cleaned)) {
        return TopUpAmountValidation(error = "请输入最多两位小数的有效美元金额")
    }
    val decimal = cleaned.toBigDecimalOrNull() ?: return TopUpAmountValidation(error = "请输入有效的美元充值金额")
    if (decimal.compareTo(BigDecimal.ZERO) <= 0) {
        return TopUpAmountValidation(error = "充值金额须大于 0")
    }
    if (minUsd != null && decimal.compareTo(BigDecimal.valueOf(minUsd)) < 0) {
        return TopUpAmountValidation(error = "充值金额不得低于 ${formatUsdDisplay(minUsd)}")
    }
    val effectiveMax = maxUsd ?: 10_000.0
    if (decimal.compareTo(BigDecimal.valueOf(effectiveMax)) > 0) {
        return TopUpAmountValidation(error = "充值金额不得高于 ${formatUsdDisplay(effectiveMax)}")
    }
    val asDouble = decimal.toDouble()
    if (!asDouble.isFinite()) {
        return TopUpAmountValidation(error = "请输入有效的美元充值金额")
    }
    return TopUpAmountValidation(validAmountUsd = asDouble)
}

internal fun signOutCurrentServerImpact(serverLabel: String?): String {
    val cleanLabel = serverLabel?.trim()?.takeIf(String::isNotEmpty)
    val target = if (cleanLabel != null) "服务器 $cleanLabel" else "当前服务器"
    return "将退出$target，清除本机登录凭据与手机能力授权，并返回登录页。不会退出服务器上的 Nous 账号；如需管理或更换 Nous 账号，请前往 Nous Portal。"
}

internal fun formatUsdInput(value: Double): String {
    if (!value.isFinite()) return ""
    return if (value % 1.0 == 0.0) {
        String.format(Locale.ROOT, "%.0f", value)
    } else {
        String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
    }
}

internal data class SubscriptionPreviewClassification(
    val normalizedEffect: String?,
    val isChargeNow: Boolean,
    val isScheduled: Boolean,
    val isNoOp: Boolean,
    val isBlocked: Boolean,
    val actionable: Boolean,
    val confirmLabel: String,
    val description: String,
)

internal fun classifySubscriptionPreviewEffect(effect: String?): SubscriptionPreviewClassification {
    val normalized = effect?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
    return when (normalized) {
        "charge_now", "upgrade" ->
            SubscriptionPreviewClassification(
                normalizedEffect = normalized,
                isChargeNow = true,
                isScheduled = false,
                isNoOp = false,
                isBlocked = false,
                actionable = true,
                confirmLabel = "确认升级",
                description = "确认后将按比例立即升级并结算本次差额。",
            )
        "scheduled" ->
            SubscriptionPreviewClassification(
                normalizedEffect = normalized,
                isChargeNow = false,
                isScheduled = true,
                isNoOp = false,
                isBlocked = false,
                actionable = true,
                confirmLabel = "预约切换",
                description = "确认后将于当前周期末切换，今天不会扣费。",
            )
        "no_op" ->
            SubscriptionPreviewClassification(
                normalizedEffect = normalized,
                isChargeNow = false,
                isScheduled = false,
                isNoOp = true,
                isBlocked = false,
                actionable = false,
                confirmLabel = "无需变更",
                description = "当前已处于该方案，无需提交变更。",
            )
        "blocked" ->
            SubscriptionPreviewClassification(
                normalizedEffect = normalized,
                isChargeNow = false,
                isScheduled = false,
                isNoOp = false,
                isBlocked = true,
                actionable = false,
                confirmLabel = "暂不可变更",
                description = "当前无法应用此方案变更，请查看说明或前往 Nous Portal 处理。",
            )
        else ->
            SubscriptionPreviewClassification(
                normalizedEffect = normalized,
                isChargeNow = false,
                isScheduled = false,
                isNoOp = false,
                isBlocked = false,
                actionable = false,
                confirmLabel = "结果未确认",
                description = "未能确认此次变更的实际后果，已禁止提交，请刷新或前往 Nous Portal 核对。",
            )
    }
}

internal class AccountPlanOperationController(
    private val actions: AccountPlanActions,
    internal val idempotency: BillingIdempotencyCoordinator = BillingIdempotencyCoordinator(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    internal val portalReturn: BillingPortalReturn = BillingPortalReturn(),
) {
    var previewDialog by mutableStateOf<SubscriptionPreviewResult?>(null)
        private set
    var previewDialogRequestedTierId by mutableStateOf<String?>(null)
        private set
    var previewDialogSubject by mutableStateOf<BillingSubjectIdentity?>(null)
        private set
    var resumeConfirmDialog by mutableStateOf<ResumeSubscriptionConfirmationTarget?>(null)
        private set
    var showTopUpDialog by mutableStateOf(false)
        private set
    var showAutoReloadDialog by mutableStateOf(false)
        private set
    var showSignOutServerDialog by mutableStateOf(false)
        private set
    var dialogSubmitting by mutableStateOf(false)
        private set
    var stepUpInProgress by mutableStateOf(false)
        private set
    var postStepUpVerificationInFlight by mutableStateOf(false)
        private set
    var postStepUpVerificationFailed by mutableStateOf(false)
        private set
    var refreshInFlight by mutableStateOf(false)
        private set
    var overviewLoading by mutableStateOf(false)
        private set
    var subscriptionRefreshFailed by mutableStateOf(false)
        private set
    var billingRefreshFailed by mutableStateOf(false)
        private set
    val isBillingRefreshStale: Boolean
        get() = billingRefreshFailed
    val isSubscriptionUnverified: Boolean
        get() {
            val sub = lastObservedSubscription
            return subscriptionRefreshFailed || sub == null || !sub.ok || sub.error != null || sub.loggedIn == false
        }
    val isAccountVerificationBlockingWrites: Boolean
        get() = stepUpInProgress || postStepUpVerificationInFlight || refreshInFlight || overviewLoading

    fun onOverviewLoadingChanged(loading: Boolean) {
        overviewLoading = loading
    }

    var activeStepUpVerification by mutableStateOf<BillingStepUpVerification?>(null)
        private set
    var localChargeStatus by mutableStateOf<BillingChargeStatusResult?>(null)
        private set
    var localChargeSubject by mutableStateOf<BillingSubjectIdentity?>(null)
        private set
    var activeUpgradeReceipt by mutableStateOf<SubscriptionUpgradeReceipt?>(null)
        private set
    var activeResumeVerification by mutableStateOf<PendingResumeVerification?>(null)
        private set
    var resumeVerificationOutcome by mutableStateOf<ResumeVerificationOutcome?>(null)
        private set
    var localBoundError by mutableStateOf<BoundBillingError?>(null)
        private set
    var localBoundErrorSubject by mutableStateOf<BillingSubjectIdentity?>(null)
        private set

    private var operationSeq = 0L
    private var latestBannerOpId = 0L
    private var latestChargeUiOpId = 0L
    private var activeChargeUiId: String? = null
    private val settledRefreshedChargeKeys = LinkedHashSet<String>()
    private val resolvedLegacyChargeSubjectKeys = LinkedHashMap<String, String>()
    private var activeSubmitOpId = 0L
    private var activeStepUpOpId = 0L
    private var activePostStepUpVerifyOpId = 0L
    private var activeRefreshCount = 0
    private var subjectEpoch = 0L
    private var reconcileSeq = 0L
    private var billingSubscriptionOrgMismatch = false
    private var pendingChargesVersion by mutableLongStateOf(0L)
    private var activeStepUpJob: Job? = null
    private var returnVerificationInFlight = false
    private var lastObservedSubject: BillingSubjectIdentity? = null
    private var lastObservedSubscription: SubscriptionStateSnapshot? = null

    fun pendingChargesForSubject(subject: BillingSubjectIdentity?): List<BillingChargeStatusResult> {
        pendingChargesVersion
        if (subject == null) return emptyList()
        return idempotency.pendingChargesFor(subject.storageKey()).map { entry ->
            BillingChargeStatusResult(
                ok = true,
                chargeId = entry.chargeId.orEmpty(),
                status = "pending",
                amountUsd = entry.target.toDoubleOrNull(),
            )
        }
    }

    fun pendingUnconfirmedWritesForSubject(subject: BillingSubjectIdentity?): List<TrackedIdempotencyEntry> {
        pendingChargesVersion
        if (subject == null) return emptyList()
        return idempotency.pendingUnconfirmedWritesFor(subject.storageKey())
    }

    fun ambiguousOrgNamePendingForSubject(subject: BillingSubjectIdentity?): List<TrackedIdempotencyEntry> {
        pendingChargesVersion
        if (subject == null || subject.orgId.isNullOrBlank()) return emptyList()
        val sub = lastObservedSubscription ?: return emptyList()
        if (!sub.orgName.isNullOrBlank()) return emptyList()
        return idempotency.pendingOrgNameOnlyEntriesForScope(
            serverLabel = subject.serverLabel,
            serverUserId = subject.serverUserId,
            botKey = subject.botKey,
        )
    }

    private fun clearPreviewDialog() {
        previewDialog = null
        previewDialogRequestedTierId = null
        previewDialogSubject = null
    }

    private fun isCurrentVisit(
        expected: BillingSubjectIdentity?,
        capturedEpoch: Long,
    ): Boolean =
        subjectEpoch == capturedEpoch &&
            expected != null &&
            lastObservedSubject != null &&
            lastObservedSubject.sameSubjectAs(expected)

    private fun isCurrentVisitOrUnbound(
        expected: BillingSubjectIdentity?,
        capturedEpoch: Long,
    ): Boolean {
        if (subjectEpoch != capturedEpoch) return false
        if (expected == null && lastObservedSubject == null) return true
        return expected != null && lastObservedSubject != null && lastObservedSubject.sameSubjectAs(expected)
    }

    private fun BillingSubjectIdentity?.sameSubjectAs(other: BillingSubjectIdentity?): Boolean = this != null && this.sameSubjectAs(other)

    private fun restorePendingChargeFor(subject: BillingSubjectIdentity) {
        val restored = idempotency.pendingChargesFor(subject.storageKey()).lastOrNull()
        if (restored?.chargeId != null) {
            localChargeStatus =
                BillingChargeStatusResult(
                    ok = true,
                    chargeId = restored.chargeId,
                    status = "pending",
                    amountUsd = restored.target.toDoubleOrNull(),
                )
            localChargeSubject = subject
        } else {
            localChargeStatus = null
            localChargeSubject = null
        }
    }

    fun openTopUpDialog() {
        showTopUpDialog = true
    }

    fun dismissTopUpDialog() {
        if (!dialogSubmitting) showTopUpDialog = false
    }

    fun openAutoReloadDialog() {
        showAutoReloadDialog = true
    }

    fun dismissAutoReloadDialog() {
        if (!dialogSubmitting) showAutoReloadDialog = false
    }

    fun openSignOutDialog() {
        showSignOutServerDialog = true
    }

    fun dismissSignOutDialog() {
        showSignOutServerDialog = false
    }

    fun dismissPreviewDialog() {
        if (!dialogSubmitting) clearPreviewDialog()
    }

    fun openResumeDialog(
        subscription: SubscriptionStateSnapshot?,
        subject: BillingSubjectIdentity =
            BillingSubjectIdentity(
                serverLabel = null,
                serverUserId = null,
                orgId = subscription?.orgId?.trim()?.takeIf(String::isNotEmpty),
                orgName = subscription?.orgName?.trim()?.takeIf(String::isNotEmpty),
            ),
    ) {
        resumeConfirmDialog = buildResumeSubscriptionTarget(subscription, subject)
    }

    fun dismissResumeDialog() {
        if (!dialogSubmitting) resumeConfirmDialog = null
    }

    fun clearUpgradeReceipt() {
        activeUpgradeReceipt = null
    }

    fun clearResumeVerification() {
        activeResumeVerification = null
        resumeVerificationOutcome = null
    }

    fun onLifecyclePause() {
        portalReturn.onPause()
    }

    suspend fun verifyOnReturnToSameSubject(currentSubject: BillingSubjectIdentity) {
        lastObservedSubject = currentSubject
        val target = portalReturn.consumeOnResume(currentSubject) ?: return
        if (returnVerificationInFlight) return
        returnVerificationInFlight = true
        try {
            if (target.chargeId != null) {
                pollCharge(target.chargeId, currentSubject)
            } else {
                refresh(fallbackMessage = "返回后核对账单状态失败", clearPriorError = localBoundError == null)
            }
        } finally {
            returnVerificationInFlight = false
        }
    }

    fun launchStepUp(scope: CoroutineScope) {
        if (stepUpInProgress) return
        activeStepUpJob = scope.launch { requestStepUp() }
    }

    fun cancelStepUp() {
        val cancelledOpId = activeStepUpOpId
        activeStepUpOpId = ++operationSeq
        if (cancelledOpId != 0L && localBoundError?.operationId == cancelledOpId) {
            localBoundError = null
            localBoundErrorSubject = null
        }
        val job = activeStepUpJob
        activeStepUpJob = null
        stepUpInProgress = false
        activeStepUpVerification = null
        job?.cancel()
    }

    private fun isIncompleteSameOrgSnapshot(
        prev: BillingSubjectIdentity,
        observed: BillingSubjectIdentity,
        subscription: SubscriptionStateSnapshot?,
    ): Boolean {
        if (prev.orgId.isNullOrBlank()) return false
        if (!observed.orgId.isNullOrBlank()) return false
        val subIncomplete =
            subscription == null || !subscription.ok || subscription.error != null || subscription.orgId.isNullOrBlank()
        if (!subIncomplete) return false
        val sameServer = prev.serverLabel.orEmpty() == observed.serverLabel.orEmpty()
        val sameUser = prev.serverUserId.orEmpty() == observed.serverUserId.orEmpty()
        val sameBot = prev.botKey.orEmpty() == observed.botKey.orEmpty()
        val sameOrgName =
            prev.orgName.isNullOrBlank() ||
                observed.orgName.isNullOrBlank() ||
                prev.orgName.equals(observed.orgName, ignoreCase = true)
        return sameServer && sameUser && sameBot && sameOrgName
    }

    fun reconcileObservedSubscription(
        subscription: SubscriptionStateSnapshot?,
        observedSubject: BillingSubjectIdentity? = null,
        billingOrgName: String? = null,
        subscriptionRefreshFailed: Boolean = false,
        billingRefreshFailed: Boolean = false,
    ) {
        // Always record the latest subscription snapshot (including authoritative loggedIn=false sign-out)
        // before any early return on incomplete same-org snapshots (#1139).
        reconcileSeq++
        lastObservedSubscription = subscription
        this.subscriptionRefreshFailed = subscriptionRefreshFailed
        this.billingRefreshFailed = billingRefreshFailed
        val cleanSubOrgName = subscription?.orgName?.trim()?.takeIf(String::isNotEmpty)
        val cleanBillingOrgName = billingOrgName?.trim()?.takeIf(String::isNotEmpty)
        val cleanObservedOrgName = observedSubject?.orgName?.trim()?.takeIf(String::isNotEmpty)
        billingSubscriptionOrgMismatch =
            cleanSubOrgName != null &&
            (
                (cleanBillingOrgName != null && !cleanBillingOrgName.equals(cleanSubOrgName, ignoreCase = true)) ||
                    (cleanObservedOrgName != null && !cleanObservedOrgName.equals(cleanSubOrgName, ignoreCase = true))
            )
        if (observedSubject != null) {
            val prev = lastObservedSubject
            if (prev != null && !prev.sameSubjectAs(observedSubject)) {
                if (isIncompleteSameOrgSnapshot(prev, observedSubject, subscription)) {
                    // Keep lastObservedSubject, subjectEpoch, verification write lock, and visible error banner intact;
                    // lastObservedSubscription above already reflects timeout/null or loggedIn=false so mutations fail closed.
                    return
                }
                subjectEpoch++
                activePostStepUpVerifyOpId++
                postStepUpVerificationInFlight = false
                postStepUpVerificationFailed = false
                // Invalidate in-flight step-up so A's verification URL never leaks onto B (#1125).
                cancelStepUp()
                // Invalidate all open confirmation dialogs across account/org switch (#1114).
                clearPreviewDialog()
                resumeConfirmDialog = null
                showTopUpDialog = false
                showAutoReloadDialog = false
                dialogSubmitting = false
                activeSubmitOpId = 0L
                restorePendingChargeFor(observedSubject)
            } else if (localChargeStatus == null || (localChargeSubject != null && !localChargeSubject.sameSubjectAs(observedSubject))) {
                restorePendingChargeFor(observedSubject)
            }
            lastObservedSubject = observedSubject
        }
        val effectiveSubject =
            observedSubject
                ?: BillingSubjectIdentity(
                    serverLabel = null,
                    serverUserId = null,
                    orgId = subscription?.orgId?.trim()?.takeIf(String::isNotEmpty),
                    orgName = subscription?.orgName?.trim()?.takeIf(String::isNotEmpty),
                )
        activeResumeVerification?.let { pending ->
            if (!pending.confirmed) {
                val outcome = verifyResumeSubscriptionState(pending, effectiveSubject, subscription)
                resumeVerificationOutcome = outcome
                if (outcome == ResumeVerificationOutcome.CONFIRMED) {
                    activeResumeVerification = pending.copy(confirmed = true)
                }
            }
        }
        if (subscription?.ok == true && subscription.error == null) {
            if (subscription.loggedIn == true &&
                !effectiveSubject.orgId.isNullOrBlank() &&
                !billingSubscriptionOrgMismatch &&
                cleanSubOrgName != null
            ) {
                if (idempotency.adoptPendingOrgNameEntries(
                        serverLabel = effectiveSubject.serverLabel,
                        serverUserId = effectiveSubject.serverUserId,
                        botKey = effectiveSubject.botKey,
                        orgName = cleanSubOrgName,
                        targetSubjectKey = effectiveSubject.storageKey(),
                        expectedOrgName = cleanSubOrgName,
                    )
                ) {
                    pendingChargesVersion++
                }
            }
            val currentTierId = subscription.currentTierId?.takeIf(String::isNotBlank)
            if (currentTierId != null) {
                val receipt = activeUpgradeReceipt
                if (receipt != null && receipt.targetTierId == currentTierId) {
                    val expectedSubject = receipt.subject
                    val subjectMatches =
                        if (expectedSubject == null) {
                            subscription.loggedIn != false
                        } else {
                            val observedOrgId = subscription.orgId?.trim()?.takeIf(String::isNotEmpty)
                            val observedOrgName = subscription.orgName?.trim()?.takeIf(String::isNotEmpty)
                            subscription.loggedIn == true &&
                                expectedSubject.sameSubjectAs(effectiveSubject) &&
                                (expectedSubject.orgId == null || observedOrgId == expectedSubject.orgId) &&
                                (
                                    expectedSubject.orgId != null ||
                                        expectedSubject.orgName == null ||
                                        observedOrgName == expectedSubject.orgName
                                )
                        }
                    if (subjectMatches &&
                        receipt.outcome in
                        setOf(
                            SubscriptionUpgradeOutcomeKind.COMPLETED,
                            SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION,
                            SubscriptionUpgradeOutcomeKind.UNCONFIRMED,
                        )
                    ) {
                        if (!receipt.confirmedBySubscriptionState) {
                            activeUpgradeReceipt = receipt.copy(confirmedBySubscriptionState = true)
                        }
                        idempotency.recordUpgradeVerified(
                            currentTierId,
                            subjectKey = expectedSubject?.storageKey().orEmpty(),
                        )
                        pendingChargesVersion++
                    }
                }
                val observedOrgId = subscription.orgId?.trim()?.takeIf(String::isNotEmpty)
                val observedOrgName = subscription.orgName?.trim()?.takeIf(String::isNotEmpty)
                val effectiveKey = effectiveSubject.storageKey()
                val effectiveOrgMatches =
                    subscription.loggedIn == true &&
                        effectiveKey.isNotEmpty() &&
                        (effectiveSubject.orgId == null || observedOrgId == effectiveSubject.orgId) &&
                        (
                            effectiveSubject.orgId != null ||
                                effectiveSubject.orgName == null ||
                                observedOrgName == effectiveSubject.orgName
                        )
                if (effectiveOrgMatches && idempotency.pendingVerificationKeyFor("upgrade", currentTierId, effectiveKey) != null) {
                    idempotency.recordUpgradeVerified(currentTierId, subjectKey = effectiveKey)
                    pendingChargesVersion++
                }
            }
        }
    }

    fun effectiveBoundError(
        state: AccountPlanUiState,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ): BoundBillingError? {
        localBoundError?.let { bound ->
            val currentErrorSubject = localBoundErrorSubject
            val matchesSubject =
                subject == null ||
                    currentErrorSubject == null ||
                    currentErrorSubject.sameSubjectAs(subject) ||
                    isIncompleteSameOrgSnapshot(currentErrorSubject, subject, lastObservedSubscription)
            if (matchesSubject) {
                return bound
            }
        }
        val stateError =
            state.lastError
                ?: state.overview.billing?.error
                ?: state.overview.subscription?.error
                ?: state.overview.freeTier?.error
                ?: return null
        val retryAction =
            if (stateError.policy.recovery == BillingRecovery.RETRY) {
                BoundRetryAction.RetryRead(AccountPlanOperation.Refresh)
            } else {
                BoundRetryAction.None
            }
        return BoundBillingError(
            operationId = 0L,
            operation = AccountPlanOperation.Refresh,
            error = stateError,
            retryAction = retryAction,
        )
    }

    private fun beginOperation(clearPriorError: Boolean = true): Long {
        val opId = ++operationSeq
        latestBannerOpId = opId
        if (clearPriorError) {
            localBoundError = null
            localBoundErrorSubject = null
        }
        return opId
    }

    private fun setErrorIfLatest(
        opId: Long,
        operation: AccountPlanOperation,
        error: BillingEnvelopeError,
        retryAction: BoundRetryAction,
        retryAtElapsedMs: Long? = null,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        if (opId == latestBannerOpId) {
            localBoundError = BoundBillingError(opId, operation, error, retryAction, retryAtElapsedMs)
            localBoundErrorSubject = subject
        }
    }

    private fun readFailureEnvelope(
        err: Throwable,
        fallback: String,
    ): BillingEnvelopeError =
        BillingEnvelopeError(
            code = "network_error",
            message = err.message?.takeIf(String::isNotBlank) ?: fallback,
        )

    private fun ambiguousFailureEnvelope(
        err: Throwable,
        fallback: String,
    ): BillingEnvelopeError =
        BillingEnvelopeError(
            code = "network_error",
            message = err.message?.takeIf(String::isNotBlank) ?: fallback,
            policy =
                BillingRefusalPolicy(
                    recovery = BillingRecovery.RETRY,
                    ambiguousMidPoll = true,
                    reuseIdempotencyKey = true,
                ),
        )

    private fun readRetryAction(
        operation: AccountPlanOperation,
        error: BillingEnvelopeError,
    ): BoundRetryAction =
        if (error.policy.recovery == BillingRecovery.RETRY) {
            BoundRetryAction.RetryRead(operation)
        } else {
            BoundRetryAction.None
        }

    private fun nonIdempotentWriteEnvelopeErrorRetry(
        operation: AccountPlanOperation,
        error: BillingEnvelopeError,
    ): BoundRetryAction =
        if (error.policy.ambiguousMidPoll) {
            BoundRetryAction.VerifyReconcile(operation, AccountPlanOperation.Refresh)
        } else {
            BoundRetryAction.None
        }

    suspend fun refresh(
        fallbackMessage: String = "刷新账号与套餐失败",
        clearPriorError: Boolean = true,
        forceSurfaceFailure: Boolean = false,
    ) {
        val capturedVerifyOpId = activePostStepUpVerifyOpId
        val capturedEpoch = subjectEpoch
        val capturedSubject = lastObservedSubject
        val beforeReconcileSeq = reconcileSeq
        val priorVerify =
            localBoundError?.takeIf {
                it.retryAction is BoundRetryAction.VerifyReconcile &&
                    (
                        (localBoundErrorSubject == null && capturedSubject == null) ||
                            localBoundErrorSubject.sameSubjectAs(capturedSubject)
                    )
            }
        val opId = beginOperation(clearPriorError = clearPriorError)
        val op = AccountPlanOperation.Refresh
        activeRefreshCount++
        refreshInFlight = true
        val outcome =
            try {
                actions.refresh()
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                Result.failure(err)
            } finally {
                activeRefreshCount = (activeRefreshCount - 1).coerceAtLeast(0)
                refreshInFlight = activeRefreshCount > 0
            }
        outcome
            .onSuccess {
                if (reconcileSeq == beforeReconcileSeq) {
                    subscriptionRefreshFailed = false
                    billingRefreshFailed = false
                }
                if (postStepUpVerificationInFlight && activePostStepUpVerifyOpId == capturedVerifyOpId) {
                    postStepUpVerificationInFlight = false
                    postStepUpVerificationFailed = false
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (reconcileSeq == beforeReconcileSeq) {
                    subscriptionRefreshFailed = true
                    billingRefreshFailed = true
                }
                val isPostStepUpLock = postStepUpVerificationInFlight && activePostStepUpVerifyOpId == capturedVerifyOpId
                if (isPostStepUpLock) {
                    postStepUpVerificationFailed = true
                }
                if (subjectEpoch != capturedEpoch && !isPostStepUpLock) return@onFailure
                if (!clearPriorError && localBoundError != null && !forceSurfaceFailure && !isPostStepUpLock) return@onFailure
                val env =
                    if (isPostStepUpLock) {
                        BillingEnvelopeError(
                            code = "account_verification_refresh_failed",
                            message = "核对当前 Nous 账号状态失败，暂未开放变更。请点击「刷新核对当前账号」重试。",
                            policy = BillingRefusalPolicy(BillingRecovery.RETRY),
                        )
                    } else {
                        readFailureEnvelope(err, fallbackMessage)
                    }
                val retryAction =
                    when {
                        isPostStepUpLock -> BoundRetryAction.RetryRead(op)
                        priorVerify != null && idempotency.hasPendingVerification -> priorVerify.retryAction
                        else -> BoundRetryAction.RetryRead(op)
                    }
                val targetOp =
                    if (!isPostStepUpLock && priorVerify != null && idempotency.hasPendingVerification) {
                        priorVerify.operation
                    } else {
                        op
                    }
                setErrorIfLatest(opId, targetOp, env, retryAction, subject = capturedSubject)
            }
    }

    suspend fun openPortal(
        rawUrl: String?,
        subject: BillingSubjectIdentity = lastObservedSubject ?: BillingSubjectIdentity(null, null, null, null),
        tierId: String? = null,
        chargeId: String? = null,
    ): Boolean {
        val target = safeBillingPortalUrl(rawUrl) ?: safeBillingPortalUrl(DEFAULT_NOUS_PORTAL_BASE_URL) ?: return false
        lastObservedSubject = subject
        val opId = beginOperation()
        val op = AccountPlanOperation.OpenPortal(rawUrl)
        val result = actions.openPortalInBrowser(target)
        if (result.isFailure) {
            val err = result.exceptionOrNull()
            if (err is CancellationException) throw err
            portalReturn.clear()
            val env = readFailureEnvelope(err ?: IllegalStateException("open failed"), "无法打开 Nous Portal 页面，请检查浏览器后重试")
            setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
            return false
        }
        portalReturn.begin(PendingPortalReturnTarget(subject = subject, tierId = tierId, chargeId = chargeId))
        return true
    }

    suspend fun openStepUpVerificationUrl(): Result<Unit> {
        val target =
            safeBillingPortalUrl(activeStepUpVerification?.verificationUrl)
                ?: return Result.failure(IllegalArgumentException("验证链接无效"))
        val result = actions.openPortalInBrowser(target)
        result.onFailure { err ->
            if (err is CancellationException) throw err
            // Preserve activeStepUpOpId and latestBannerOpId; never overwrite a newer operation's banner (#1160).
            if (activeStepUpOpId == latestBannerOpId) {
                localBoundError =
                    BoundBillingError(
                        operationId = activeStepUpOpId,
                        operation = AccountPlanOperation.OpenPortal(target.toString()),
                        error = readFailureEnvelope(err, "无法打开验证页面，请检查系统默认浏览器"),
                        retryAction = BoundRetryAction.None,
                    )
                localBoundErrorSubject = lastObservedSubject
            }
        }
        return result
    }

    suspend fun signInNous() {
        val opId = beginOperation()
        val op = AccountPlanOperation.SignInNous
        actions.signInNous().onFailure { err ->
            if (err is CancellationException) throw err
            val env = readFailureEnvelope(err, "发起 Nous 登录失败")
            setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
        }
    }

    suspend fun signOutCurrentServer() {
        showSignOutServerDialog = false
        val opId = beginOperation()
        val op = AccountPlanOperation.SignOutCurrentServer
        actions.signOutCurrentServer().onFailure { err ->
            if (err is CancellationException) throw err
            val env = ambiguousFailureEnvelope(err, "退出当前服务器失败，请刷新核对当前状态")
            setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh))
        }
    }

    suspend fun reconnectNous() {
        val opId = beginOperation()
        val op = AccountPlanOperation.ReconnectNous
        actions.reconnectNous().onFailure { err ->
            if (err is CancellationException) throw err
            val env = readFailureEnvelope(err, "重新连接 Nous 授权失败")
            setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
        }
    }

    // No client-side short timeout here; wait for NativeGateway's 300_000L ms step-up timeout or user cancellation.
    suspend fun requestStepUp() {
        if (stepUpInProgress) return
        val capturedEpoch = subjectEpoch
        val expectedSubject = lastObservedSubject
        val opId = beginOperation()
        val op = AccountPlanOperation.RequestStepUp
        activeStepUpOpId = opId
        stepUpInProgress = true
        activeStepUpVerification = null
        try {
            actions
                .requestStepUp(
                    onVerification = { verification ->
                        if (opId == activeStepUpOpId &&
                            stepUpInProgress &&
                            isCurrentVisitOrUnbound(expectedSubject, capturedEpoch)
                        ) {
                            activeStepUpVerification = verification
                        }
                    },
                ).onSuccess { step ->
                    if (activeStepUpOpId != opId || !isCurrentVisitOrUnbound(expectedSubject, capturedEpoch)) return@onSuccess
                    val verifyOpId = ++activePostStepUpVerifyOpId
                    // Lock writes across post-step-up verification refresh for both granted=true and granted=false (#1127).
                    postStepUpVerificationInFlight = true
                    postStepUpVerificationFailed = false
                    activeStepUpVerification = null
                    stepUpInProgress = false
                    try {
                        when {
                            step.error != null -> {
                                setErrorIfLatest(
                                    opId,
                                    op,
                                    step.error,
                                    readRetryAction(op, step.error),
                                    retryAtElapsedMs = computeRetryAtElapsedMs(step.error, clockMs()),
                                    subject = expectedSubject,
                                )
                                refresh(
                                    fallbackMessage = "验证完成后核对账号与账单状态失败",
                                    clearPriorError = false,
                                    forceSurfaceFailure = true,
                                )
                            }
                            step.ok && step.granted -> {
                                if (opId == latestBannerOpId) {
                                    localBoundError = null
                                    localBoundErrorSubject = null
                                }
                                refresh(
                                    fallbackMessage = "验证完成后刷新账单状态失败",
                                    forceSurfaceFailure = true,
                                )
                            }
                            else -> {
                                val env =
                                    BillingEnvelopeError(
                                        code = "insufficient_scope",
                                        message =
                                            "未授予账单操作权限（需由具备账单管理权限的成员批准）；" +
                                                "已触发账号与账单状态只读核对，不会据此判定扣费结果。",
                                        portalUrl = step.portalUrl,
                                        policy = BillingRefusalPolicy(BillingRecovery.RETRY),
                                    )
                                setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op), subject = expectedSubject)
                                refresh(
                                    fallbackMessage = "验证完成后核对账号与账单状态失败",
                                    clearPriorError = false,
                                    forceSurfaceFailure = true,
                                )
                            }
                        }
                    } catch (err: CancellationException) {
                        if (activePostStepUpVerifyOpId == verifyOpId) {
                            postStepUpVerificationInFlight = false
                            postStepUpVerificationFailed = false
                        }
                        throw err
                    } catch (_: Exception) {
                        if (activePostStepUpVerifyOpId == verifyOpId) {
                            postStepUpVerificationFailed = true
                            val env =
                                BillingEnvelopeError(
                                    code = "account_verification_refresh_failed",
                                    message = "核对当前 Nous 账号状态失败，暂未开放变更。请点击「刷新核对当前账号」重试。",
                                    policy = BillingRefusalPolicy(BillingRecovery.RETRY),
                                )
                            setErrorIfLatest(
                                opId,
                                AccountPlanOperation.Refresh,
                                env,
                                BoundRetryAction.RetryRead(AccountPlanOperation.Refresh),
                                subject = expectedSubject,
                            )
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (activeStepUpOpId != opId || !isCurrentVisitOrUnbound(expectedSubject, capturedEpoch)) return@onFailure
                    val env = readFailureEnvelope(err, "账单权限验证超时或连接中断，请重试")
                    setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op), subject = expectedSubject)
                }
        } finally {
            if (activeStepUpOpId == opId && subjectEpoch == capturedEpoch) {
                stepUpInProgress = false
                activeStepUpVerification = null
                activeStepUpJob = null
            }
        }
    }

    suspend fun pollCharge(
        chargeId: String,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        val expectedSubject = subject ?: lastObservedSubject
        val expectedSubjectKey = expectedSubject?.storageKey()?.takeIf(String::isNotEmpty)
        val capturedEpoch = subjectEpoch
        val opId = beginOperation()
        latestChargeUiOpId = opId
        activeChargeUiId = chargeId
        val op = AccountPlanOperation.PollCharge(chargeId)
        val directTracked = idempotency.trackedChargeById(chargeId, subjectKey = expectedSubjectKey)
        val ambiguousMatch =
            if (directTracked == null) {
                ambiguousOrgNamePendingForSubject(expectedSubject)
                    .filter { it.pendingKind == IdempotencyPendingKind.TRACKED_CHARGE_PENDING && it.chargeId == chargeId }
                    .singleOrNull()
            } else {
                null
            }
        val legacyMapToken =
            expectedSubjectKey?.let { key ->
                "$key|${chargeId.trim()}"
            }
        if (ambiguousMatch != null && legacyMapToken != null && ambiguousMatch.subjectKey.isNotBlank()) {
            resolvedLegacyChargeSubjectKeys.remove(legacyMapToken)
            resolvedLegacyChargeSubjectKeys[legacyMapToken] = ambiguousMatch.subjectKey
            while (resolvedLegacyChargeSubjectKeys.size > 256) {
                val oldest = resolvedLegacyChargeSubjectKeys.entries.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                } else {
                    break
                }
            }
        }
        val rememberedLegacyKey =
            if (directTracked == null && ambiguousMatch == null && legacyMapToken != null) {
                resolvedLegacyChargeSubjectKeys[legacyMapToken]
            } else {
                null
            }
        val tracked = directTracked ?: ambiguousMatch
        val trackingSubjectKey = tracked?.subjectKey?.takeIf(String::isNotEmpty) ?: rememberedLegacyKey ?: expectedSubjectKey
        // Only bind TopUp retry to direct current-subject tracked charges, never across ambiguous legacy keys.
        val originalWrite =
            directTracked?.target?.toDoubleOrNull()?.let {
                AccountPlanOperation.TopUp(it, directTracked.key, expectedSubject)
            } ?: op
        actions
            .pollCharge(chargeId)
            .onSuccess { res ->
                when {
                    res.error != null -> {
                        val isInvalidCharge = res.error.code.equals("invalid_charge_id", ignoreCase = true)
                        if (isInvalidCharge && !trackingSubjectKey.isNullOrBlank()) {
                            idempotency.recordChargeTerminal(chargeId, subjectKey = trackingSubjectKey)
                            pendingChargesVersion++
                        }
                        if (!isCurrentVisit(expectedSubject, capturedEpoch)) return@onSuccess
                        // Never let a late non-terminal error overwrite an already-settled charge (#1164).
                        if (!isInvalidCharge && idempotency.isChargeTerminal(chargeId, trackingSubjectKey)) return@onSuccess
                        if (opId == latestChargeUiOpId) {
                            localChargeStatus = res
                            localChargeSubject = expectedSubject
                            activeChargeUiId = chargeId
                        }
                        val retryAt = computeRetryAtElapsedMs(res.error, clockMs())
                        val retryAction =
                            when {
                                res.error.policy.ambiguousMidPoll -> BoundRetryAction.VerifyReconcile(originalWrite, op)
                                res.error.policy.recovery == BillingRecovery.RETRY -> BoundRetryAction.RetryRead(op)
                                else -> BoundRetryAction.None
                            }
                        setErrorIfLatest(opId, op, res.error, retryAction, retryAtElapsedMs = retryAt, subject = expectedSubject)
                    }
                    isChargeSettledStatus(res.status) -> {
                        if (!trackingSubjectKey.isNullOrBlank()) {
                            idempotency.recordChargeTerminal(chargeId, subjectKey = trackingSubjectKey)
                            pendingChargesVersion++
                        }
                        val sameDisplayedCharge = opId == latestChargeUiOpId || activeChargeUiId == chargeId
                        if (!isCurrentVisit(expectedSubject, capturedEpoch) || !sameDisplayedCharge) return@onSuccess
                        localChargeStatus = res
                        localChargeSubject = expectedSubject
                        activeChargeUiId = chargeId
                        if (localBoundError?.operation == op) {
                            localBoundError = null
                            localBoundErrorSubject = null
                        }
                        val refreshToken = "${trackingSubjectKey.orEmpty()}|${chargeId.trim()}"
                        if (settledRefreshedChargeKeys.add(refreshToken)) {
                            while (settledRefreshedChargeKeys.size > 256) {
                                val oldest = settledRefreshedChargeKeys.iterator()
                                if (oldest.hasNext()) {
                                    oldest.next()
                                    oldest.remove()
                                } else {
                                    break
                                }
                            }
                            refresh(fallbackMessage = "充值已入账，刷新余额失败", clearPriorError = false)
                        }
                    }
                    isChargeFailedStatus(res.status) -> {
                        val alreadySettledUi =
                            localChargeStatus?.chargeId == chargeId && isChargeSettledStatus(localChargeStatus?.status)
                        if (!trackingSubjectKey.isNullOrBlank()) {
                            idempotency.recordChargeTerminal(chargeId, subjectKey = trackingSubjectKey)
                            pendingChargesVersion++
                        }
                        val sameDisplayedCharge = opId == latestChargeUiOpId || activeChargeUiId == chargeId
                        if (!isCurrentVisit(expectedSubject, capturedEpoch) || !sameDisplayedCharge || alreadySettledUi) {
                            return@onSuccess
                        }
                        localChargeStatus = res
                        localChargeSubject = expectedSubject
                        activeChargeUiId = chargeId
                        val reason = res.reason?.trim()?.lowercase()
                        val recovery =
                            if (reason in
                                setOf("authentication_required", "payment_method_expired", "card_declined", "processing_error")
                            ) {
                                BillingRecovery.PORTAL
                            } else {
                                BillingRecovery.NONE
                            }
                        val env =
                            BillingEnvelopeError(
                                code = reason ?: "charge_failed",
                                message = localizeChargeFailureReason(res.reason),
                                policy = BillingRefusalPolicy(recovery),
                            )
                        setErrorIfLatest(opId, op, env, BoundRetryAction.None, subject = expectedSubject)
                    }
                    else -> {
                        if (!isCurrentVisit(expectedSubject, capturedEpoch) || opId != latestChargeUiOpId) return@onSuccess
                        // Ignore late non-terminal response for an already-settled chargeId (#1146).
                        if (idempotency.isChargeTerminal(chargeId, trackingSubjectKey)) return@onSuccess
                        localChargeStatus = res
                        localChargeSubject = expectedSubject
                        activeChargeUiId = chargeId
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentVisit(expectedSubject, capturedEpoch)) return@onFailure
                // Never overwrite a known settled charge with a concurrent/late poll failure (#1164).
                if (idempotency.isChargeTerminal(chargeId, trackingSubjectKey)) return@onFailure
                val env = ambiguousFailureEnvelope(err, "查询充值结算状态失败，请先按原充值单号查询状态")
                setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(originalWrite, op), subject = expectedSubject)
            }
    }

    suspend fun previewTier(
        tierId: String,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(AccountPlanOperation.PreviewTier(tierId), subject ?: lastObservedSubject)
            return
        }
        val opId = beginOperation()
        val op = AccountPlanOperation.PreviewTier(tierId)
        val liveSubject = lastObservedSubject
        val expectedSubject = subject ?: liveSubject
        val capturedEpoch = subjectEpoch
        if (expectedSubject == null || liveSubject == null || !expectedSubject.sameSubjectAs(liveSubject)) {
            rejectStaleSubjectWrite(opId, op)
            return
        }
        if (isSubjectOrgUnverified(expectedSubject, action = "upgrade", target = tierId)) {
            rejectUnverifiedOrgIdentity(opId, op, expectedSubject, action = "upgrade", target = tierId)
            return
        }
        val requestedTierId = tierId.trim()
        actions
            .previewTierChange(tierId)
            .onSuccess { res ->
                if (!isCurrentVisit(expectedSubject, capturedEpoch)) return@onSuccess
                if (res.error != null) {
                    setErrorIfLatest(
                        opId,
                        op,
                        res.error,
                        readRetryAction(op, res.error),
                        retryAtElapsedMs = computeRetryAtElapsedMs(res.error, clockMs()),
                        subject = expectedSubject,
                    )
                } else {
                    val returnedTargetId = res.targetTierId?.trim()?.takeIf(String::isNotEmpty)
                    if (returnedTargetId == null || returnedTargetId != requestedTierId) {
                        clearPreviewDialog()
                        val env =
                            BillingEnvelopeError(
                                code = "preview_rejected",
                                message = "返回的套餐报价目标与所选方案不一致，已阻止变更，请刷新后重试。",
                                policy = BillingRefusalPolicy(BillingRecovery.NONE),
                            )
                        setErrorIfLatest(opId, op, env, BoundRetryAction.None, subject = expectedSubject)
                    } else if (opId == latestBannerOpId) {
                        previewDialog = res.copy(targetTierId = returnedTargetId)
                        previewDialogRequestedTierId = requestedTierId
                        previewDialogSubject = expectedSubject
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentVisit(expectedSubject, capturedEpoch)) return@onFailure
                val env = readFailureEnvelope(err, "获取套餐变更报价失败")
                setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op), subject = expectedSubject)
            }
    }

    private val ambiguousBillingErrorCodes = setOf("internal_error", "network_error", "endpoint_unavailable")

    private fun rejectStaleSubjectWrite(
        opId: Long,
        op: AccountPlanOperation,
    ) {
        val env =
            BillingEnvelopeError(
                code = "stale_target",
                message = "当前账号或组织已变化，未向新主体提交原账单请求，请先刷新核对当前账号。",
                policy = BillingRefusalPolicy(BillingRecovery.RETRY),
            )
        setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh))
    }

    private fun rejectWhileVerifyingAccount(
        op: AccountPlanOperation,
        subject: BillingSubjectIdentity?,
    ) {
        val existing = localBoundError
        val existingRetry = existing?.retryAction
        if (existingRetry is BoundRetryAction.RetryRead && existingRetry.operation == AccountPlanOperation.Refresh) {
            return
        }
        val env =
            BillingEnvelopeError(
                code = "account_verification_pending",
                message = "正在核对当前 Nous 账号与权限状态，完成前暂未提交变更，请稍候。",
                policy = BillingRefusalPolicy(BillingRecovery.NONE),
            )
        localBoundError = BoundBillingError(activeStepUpOpId, op, env, BoundRetryAction.None)
        localBoundErrorSubject = subject
    }

    private fun hasAmbiguousOrgNamePending(
        subject: BillingSubjectIdentity,
        action: String?,
        target: String?,
    ): Boolean {
        if (subject.orgId.isNullOrBlank() || action == null || target == null) return false
        val sub = lastObservedSubscription ?: return false
        if (!sub.orgName.isNullOrBlank()) return false
        return idempotency
            .pendingOrgNameOnlyEntriesForScope(
                serverLabel = subject.serverLabel,
                serverUserId = subject.serverUserId,
                botKey = subject.botKey,
                action = action,
                target = target,
            ).isNotEmpty()
    }

    private fun isSubjectOrgUnverified(
        subject: BillingSubjectIdentity?,
        action: String? = null,
        target: String? = null,
    ): Boolean {
        if (subject == null) return true
        if (billingSubscriptionOrgMismatch) return true
        if (subscriptionRefreshFailed) return true
        if (billingRefreshFailed && action in setOf("charge", "auto_reload")) return true
        val sub = lastObservedSubscription
        // Require a fresh valid subscription snapshot even if a prior orgId is still cached (#1146).
        if (sub == null || !sub.ok || sub.error != null || sub.loggedIn == false) return true
        if (!subject.orgId.isNullOrBlank()) {
            return hasAmbiguousOrgNamePending(subject, action, target)
        }
        if (sub.loggedIn != true || !sub.orgId.isNullOrBlank()) return true
        return action != null &&
            target != null &&
            idempotency.hasPendingWriteMatchingScope(
                serverLabel = subject.serverLabel,
                serverUserId = subject.serverUserId,
                botKey = subject.botKey,
                action = action,
                target = target,
                requireNonBlankOrgId = true,
            )
    }

    private fun rejectUnverifiedOrgIdentity(
        opId: Long,
        op: AccountPlanOperation,
        subject: BillingSubjectIdentity,
        action: String,
        target: String,
    ) {
        val hasMatchingPending =
            idempotency.hasPendingWriteMatchingScope(
                serverLabel = subject.serverLabel,
                serverUserId = subject.serverUserId,
                botKey = subject.botKey,
                action = action,
                target = target,
            )
        val loginContradiction = lastObservedSubscription?.loggedIn == false
        val ambiguousOrgNameLink = hasAmbiguousOrgNamePending(subject, action, target)
        val refreshStaleForAction =
            subscriptionRefreshFailed || (billingRefreshFailed && action in setOf("charge", "auto_reload"))
        val message =
            when {
                refreshStaleForAction ->
                    "本轮刷新未能核实最新套餐与账单状态，旧报价暂不可提交，请刷新后再确认。"
                billingSubscriptionOrgMismatch ->
                    "账单组织名称与订阅组织不一致，已阻止自动关联或提交变更，请先刷新核对当前账号与组织。"
                ambiguousOrgNameLink ->
                    "检测到同账号下存在未绑定组织标识的待核对记录，且订阅未返回组织名称，无法确认归属，已阻止生成新请求，请先刷新核对。"
                hasMatchingPending && loginContradiction ->
                    "检测到同账号下存在待核对账单记录，但订阅登录状态或组织标识未核验，已阻止生成新请求，请先刷新核对。"
                hasMatchingPending ->
                    "检测到同账号下存在待核对账单记录，但暂未获取组织标识，已阻止生成新请求，请先刷新核对。"
                loginContradiction ->
                    "订阅状态显示尚未登录或与当前账单登录状态不一致，已阻止提交变更，请先刷新核对当前账号。"
                else ->
                    "暂未核验当前组织标识（订阅状态尚未返回），已阻止提交变更，请先刷新核对。"
            }
        val env =
            BillingEnvelopeError(
                code = "org_identity_unverified",
                message = message,
                policy = BillingRefusalPolicy(BillingRecovery.RETRY),
            )
        setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), subject = subject)
    }

    private fun rejectPersistenceFailure(
        opId: Long,
        op: AccountPlanOperation,
        subject: BillingSubjectIdentity,
        label: String,
    ) {
        val env =
            BillingEnvelopeError(
                code = "persistence_failed",
                message = "无法本地保存待核对记录，已阻止提交${label}请求，请检查设备存储后重试。",
                policy = BillingRefusalPolicy(BillingRecovery.NONE),
            )
        setErrorIfLatest(opId, op, env, BoundRetryAction.None, subject = subject)
    }

    private fun rejectPreviewTargetMismatch(
        opId: Long,
        op: AccountPlanOperation,
        subject: BillingSubjectIdentity?,
    ) {
        clearPreviewDialog()
        val env =
            BillingEnvelopeError(
                code = "preview_rejected",
                message = "报价目标与所选方案不一致，已阻止提交，请刷新后重试。",
                policy = BillingRefusalPolicy(BillingRecovery.NONE),
            )
        setErrorIfLatest(opId, op, env, BoundRetryAction.None, subject = subject)
    }

    private fun previewMatchesTier(tierId: String?): Boolean {
        val dialog = previewDialog ?: return true
        val expected = tierId?.trim()?.takeIf(String::isNotEmpty) ?: return false
        val previewTarget = dialog.targetTierId?.trim()?.takeIf(String::isNotEmpty) ?: return false
        val requestedTarget = previewDialogRequestedTierId?.trim()?.takeIf(String::isNotEmpty)
        return previewTarget == expected && (requestedTarget == null || requestedTarget == expected)
    }

    suspend fun executeUpgrade(
        tierId: String,
        pinnedKey: String? = null,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        if (dialogSubmitting) return
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(
                AccountPlanOperation.UpgradeTier(tierId, pinnedKey.orEmpty(), subject ?: lastObservedSubject),
                subject ?: lastObservedSubject,
            )
            return
        }
        val opId = beginOperation()
        val liveSubject = lastObservedSubject
        val effectiveSubject = subject ?: liveSubject
        val capturedEpoch = subjectEpoch
        val subjectKey = effectiveSubject?.storageKey().orEmpty()
        if (liveSubject != null &&
            effectiveSubject != null &&
            isIncompleteSameOrgSnapshot(liveSubject, effectiveSubject, lastObservedSubscription)
        ) {
            clearPreviewDialog()
            rejectUnverifiedOrgIdentity(
                opId,
                AccountPlanOperation.UpgradeTier(tierId, pinnedKey.orEmpty(), liveSubject),
                liveSubject,
                action = "upgrade",
                target = tierId,
            )
            return
        }
        val subjectMismatch =
            effectiveSubject == null ||
                liveSubject == null ||
                (subject != null && !subject.sameSubjectAs(liveSubject)) ||
                (previewDialogSubject != null && !previewDialogSubject.sameSubjectAs(liveSubject))
        if (subjectMismatch) {
            clearPreviewDialog()
            rejectStaleSubjectWrite(opId, AccountPlanOperation.UpgradeTier(tierId, pinnedKey.orEmpty(), effectiveSubject))
            return
        }
        if (isSubjectOrgUnverified(effectiveSubject, action = "upgrade", target = tierId)) {
            clearPreviewDialog()
            rejectUnverifiedOrgIdentity(
                opId,
                AccountPlanOperation.UpgradeTier(tierId, pinnedKey.orEmpty(), effectiveSubject),
                effectiveSubject,
                action = "upgrade",
                target = tierId,
            )
            return
        }
        if (tierId.isBlank() || !previewMatchesTier(tierId)) {
            rejectPreviewTargetMismatch(
                opId,
                AccountPlanOperation.UpgradeTier(tierId, pinnedKey.orEmpty(), effectiveSubject),
                effectiveSubject,
            )
            return
        }
        val subOrgNameForAdopt = lastObservedSubscription?.orgName?.trim()?.takeIf(String::isNotEmpty)
        if (!effectiveSubject.orgId.isNullOrBlank() &&
            !billingSubscriptionOrgMismatch &&
            subOrgNameForAdopt != null &&
            idempotency.adoptPendingOrgNameEntries(
                serverLabel = effectiveSubject.serverLabel,
                serverUserId = effectiveSubject.serverUserId,
                botKey = effectiveSubject.botKey,
                orgName = subOrgNameForAdopt,
                targetSubjectKey = subjectKey,
                expectedOrgName = subOrgNameForAdopt,
            )
        ) {
            pendingChargesVersion++
        }
        val key = pinnedKey ?: idempotency.keyFor("upgrade", tierId, subjectKey = subjectKey)
        val op = AccountPlanOperation.UpgradeTier(tierId, key, effectiveSubject)
        activeSubmitOpId = opId
        dialogSubmitting = true
        // Persist minimal unconfirmed record before dispatch so CancellationException never loses the key (#1125).
        val persisted = idempotency.recordWriteDispatchedPending("upgrade", tierId, key, subjectKey = subjectKey)
        pendingChargesVersion++
        if (!persisted) {
            dialogSubmitting = false
            clearPreviewDialog()
            rejectPersistenceFailure(opId, op, effectiveSubject, "升级")
            return
        }
        try {
            actions
                .confirmTierUpgrade(tierId, key)
                .onSuccess { res ->
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        clearPreviewDialog()
                    }
                    if (res.error != null) {
                        val echoedKey = res.idempotencyKey?.takeIf(String::isNotBlank) ?: key
                        val opWithKey = AccountPlanOperation.UpgradeTier(tierId, echoedKey, effectiveSubject)
                        val isAmbiguous =
                            res.error.policy.ambiguousMidPoll ||
                                res.error.code.lowercase() in ambiguousBillingErrorCodes
                        val isSafeServerRetry = !isAmbiguous && res.error.policy.reuseIdempotencyKey
                        when {
                            isSafeServerRetry -> {
                                idempotency.recordOutcome(
                                    action = "upgrade",
                                    target = tierId,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = false,
                                    echoedKey = echoedKey,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    setErrorIfLatest(
                                        opId,
                                        opWithKey,
                                        res.error,
                                        BoundRetryAction.SafeRetryIdempotentWrite(opWithKey),
                                        retryAtElapsedMs = computeRetryAtElapsedMs(res.error, clockMs()),
                                        subject = effectiveSubject,
                                    )
                                }
                            }
                            isAmbiguous -> {
                                idempotency.recordOutcome(
                                    action = "upgrade",
                                    target = tierId,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = true,
                                    echoedKey = echoedKey,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    setErrorIfLatest(
                                        opId,
                                        opWithKey,
                                        res.error,
                                        BoundRetryAction.VerifyReconcile(opWithKey, AccountPlanOperation.Refresh),
                                        subject = effectiveSubject,
                                    )
                                }
                            }
                            else -> {
                                idempotency.recordOutcome(
                                    action = "upgrade",
                                    target = tierId,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = false,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    setErrorIfLatest(opId, opWithKey, res.error, BoundRetryAction.None, subject = effectiveSubject)
                                }
                            }
                        }
                    } else {
                        val receipt = classifySubscriptionUpgradeResult(tierId, res).copy(subject = effectiveSubject)
                        if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                            activeUpgradeReceipt = receipt
                        }
                        when (receipt.outcome) {
                            SubscriptionUpgradeOutcomeKind.COMPLETED -> {
                                idempotency.recordOutcome("upgrade", tierId, true, null, subjectKey = subjectKey, expectedKey = key)
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    refresh(fallbackMessage = "升级后刷新套餐状态失败")
                                }
                            }
                            SubscriptionUpgradeOutcomeKind.ALREADY_ON_TIER -> {
                                idempotency.recordOutcome("upgrade", tierId, true, null, subjectKey = subjectKey, expectedKey = key)
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    refresh(fallbackMessage = "刷新套餐状态失败")
                                }
                            }
                            SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION -> {
                                idempotency.recordUpgradeRequiresAction(
                                    tierId,
                                    res.idempotencyKey,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                            }
                            SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED -> {
                                idempotency.recordOutcome(
                                    "upgrade",
                                    tierId,
                                    false,
                                    null,
                                    ambiguous = false,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    val env =
                                        BillingEnvelopeError(
                                            code = receipt.reason ?: "payment_failed",
                                            message = receipt.message,
                                            portalUrl = receipt.recoveryUrl,
                                            policy = BillingRefusalPolicy(BillingRecovery.PORTAL),
                                        )
                                    setErrorIfLatest(opId, op, env, BoundRetryAction.None, subject = effectiveSubject)
                                }
                            }
                            SubscriptionUpgradeOutcomeKind.UNCONFIRMED -> {
                                idempotency.recordOutcome(
                                    action = "upgrade",
                                    target = tierId,
                                    succeeded = false,
                                    error = null,
                                    ambiguous = true,
                                    echoedKey = res.idempotencyKey,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    val env =
                                        BillingEnvelopeError(
                                            code = "upgrade_unconfirmed",
                                            message = receipt.message,
                                            portalUrl = receipt.recoveryUrl,
                                            policy = BillingRefusalPolicy(BillingRecovery.RETRY, ambiguousMidPoll = true),
                                        )
                                    setErrorIfLatest(
                                        opId,
                                        op,
                                        env,
                                        BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                                        subject = effectiveSubject,
                                    )
                                }
                            }
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        clearPreviewDialog()
                    }
                    val env = ambiguousFailureEnvelope(err, "升级请求结果未确认，请先刷新核对套餐状态")
                    idempotency.recordOutcome("upgrade", tierId, false, env, ambiguous = true, subjectKey = subjectKey, expectedKey = key)
                    pendingChargesVersion++
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        setErrorIfLatest(
                            opId,
                            op,
                            env,
                            BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                            subject = effectiveSubject,
                        )
                    }
                }
        } finally {
            if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
        }
    }

    suspend fun executeTopUp(
        amountUsd: Double,
        pinnedKey: String? = null,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        if (dialogSubmitting) return
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(
                AccountPlanOperation.TopUp(amountUsd, pinnedKey.orEmpty(), subject ?: lastObservedSubject),
                subject ?: lastObservedSubject,
            )
            return
        }
        val target = String.format(Locale.ROOT, "%.2f", amountUsd)
        val liveSubject = lastObservedSubject
        val effectiveSubject = subject ?: liveSubject
        val capturedEpoch = subjectEpoch
        val subjectKey = effectiveSubject?.storageKey().orEmpty()
        if (liveSubject != null &&
            effectiveSubject != null &&
            isIncompleteSameOrgSnapshot(liveSubject, effectiveSubject, lastObservedSubscription)
        ) {
            showTopUpDialog = false
            rejectUnverifiedOrgIdentity(
                beginOperation(),
                AccountPlanOperation.TopUp(amountUsd, pinnedKey.orEmpty(), liveSubject),
                liveSubject,
                action = "charge",
                target = target,
            )
            return
        }
        val subjectMismatch =
            effectiveSubject == null ||
                liveSubject == null ||
                (subject != null && !subject.sameSubjectAs(liveSubject))
        if (subjectMismatch) {
            showTopUpDialog = false
            rejectStaleSubjectWrite(beginOperation(), AccountPlanOperation.TopUp(amountUsd, pinnedKey.orEmpty(), effectiveSubject))
            return
        }
        if (isSubjectOrgUnverified(effectiveSubject, action = "charge", target = target)) {
            showTopUpDialog = false
            rejectUnverifiedOrgIdentity(
                beginOperation(),
                AccountPlanOperation.TopUp(amountUsd, pinnedKey.orEmpty(), effectiveSubject),
                effectiveSubject,
                action = "charge",
                target = target,
            )
            return
        }
        val subOrgNameForAdopt = lastObservedSubscription?.orgName?.trim()?.takeIf(String::isNotEmpty)
        if (!effectiveSubject.orgId.isNullOrBlank() &&
            !billingSubscriptionOrgMismatch &&
            subOrgNameForAdopt != null &&
            idempotency.adoptPendingOrgNameEntries(
                serverLabel = effectiveSubject.serverLabel,
                serverUserId = effectiveSubject.serverUserId,
                botKey = effectiveSubject.botKey,
                orgName = subOrgNameForAdopt,
                targetSubjectKey = subjectKey,
                expectedOrgName = subOrgNameForAdopt,
            )
        ) {
            pendingChargesVersion++
        }
        val existingChargeId = idempotency.pendingChargeIdFor("charge", target, subjectKey = subjectKey)
        if (existingChargeId != null) {
            showTopUpDialog = false
            pollCharge(existingChargeId, effectiveSubject)
            return
        }
        val opId = beginOperation()
        val key = pinnedKey ?: idempotency.keyFor("charge", target, subjectKey = subjectKey)
        val op = AccountPlanOperation.TopUp(amountUsd, key, effectiveSubject)
        activeSubmitOpId = opId
        dialogSubmitting = true
        // Persist minimal unconfirmed record before dispatch so CancellationException never loses the key (#1125).
        val persisted = idempotency.recordWriteDispatchedPending("charge", target, key, subjectKey = subjectKey)
        pendingChargesVersion++
        if (!persisted) {
            dialogSubmitting = false
            showTopUpDialog = false
            rejectPersistenceFailure(opId, op, effectiveSubject, "充值")
            return
        }
        try {
            actions
                .startTopUp(amountUsd, key)
                .onSuccess { res ->
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        showTopUpDialog = false
                    }
                    if (res.error != null) {
                        val echoedKey = res.idempotencyKey?.takeIf(String::isNotBlank) ?: key
                        val opWithKey = AccountPlanOperation.TopUp(amountUsd, echoedKey, effectiveSubject)
                        val isAmbiguous =
                            res.error.policy.ambiguousMidPoll ||
                                res.error.code.lowercase() in ambiguousBillingErrorCodes
                        val isSafeServerRetry = !isAmbiguous && res.error.policy.reuseIdempotencyKey
                        when {
                            isSafeServerRetry -> {
                                idempotency.recordOutcome(
                                    action = "charge",
                                    target = target,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = false,
                                    echoedKey = echoedKey,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    setErrorIfLatest(
                                        opId,
                                        opWithKey,
                                        res.error,
                                        BoundRetryAction.SafeRetryIdempotentWrite(opWithKey),
                                        retryAtElapsedMs = computeRetryAtElapsedMs(res.error, clockMs()),
                                        subject = effectiveSubject,
                                    )
                                }
                            }
                            isAmbiguous -> {
                                idempotency.recordOutcome(
                                    action = "charge",
                                    target = target,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = true,
                                    echoedKey = echoedKey,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    setErrorIfLatest(
                                        opId,
                                        opWithKey,
                                        res.error,
                                        BoundRetryAction.VerifyReconcile(opWithKey, AccountPlanOperation.Refresh),
                                        subject = effectiveSubject,
                                    )
                                }
                            }
                            else -> {
                                idempotency.recordOutcome(
                                    action = "charge",
                                    target = target,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = false,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                    setErrorIfLatest(opId, opWithKey, res.error, BoundRetryAction.None, subject = effectiveSubject)
                                }
                            }
                        }
                    } else {
                        val chargeId = res.chargeId?.trim()?.takeIf(String::isNotEmpty)
                        if (chargeId != null) {
                            val accepted =
                                idempotency.recordChargeAccepted(
                                    "charge",
                                    target,
                                    chargeId,
                                    res.idempotencyKey,
                                    subjectKey = subjectKey,
                                    expectedKey = key,
                                )
                            if (accepted) {
                                pendingChargesVersion++
                                if (isCurrentVisit(effectiveSubject, capturedEpoch) && opId >= latestChargeUiOpId) {
                                    latestChargeUiOpId = opId
                                    activeChargeUiId = chargeId
                                    localChargeStatus =
                                        BillingChargeStatusResult(
                                            ok = true,
                                            chargeId = chargeId,
                                            status = "pending",
                                            amountUsd = amountUsd,
                                        )
                                    localChargeSubject = effectiveSubject
                                    pollCharge(chargeId, effectiveSubject)
                                }
                            }
                        } else {
                            val echoedKey = res.idempotencyKey?.takeIf(String::isNotBlank) ?: key
                            val opWithKey = AccountPlanOperation.TopUp(amountUsd, echoedKey, effectiveSubject)
                            val env =
                                BillingEnvelopeError(
                                    code = "network_error",
                                    message = "未返回充值单号，无法确认是否扣款。请先查看账单。",
                                    portalUrl = res.portalUrl,
                                    policy =
                                        BillingRefusalPolicy(
                                            recovery = BillingRecovery.RETRY,
                                            ambiguousMidPoll = true,
                                            reuseIdempotencyKey = true,
                                        ),
                                )
                            idempotency.recordOutcome(
                                action = "charge",
                                target = target,
                                succeeded = false,
                                error = env,
                                ambiguous = true,
                                echoedKey = echoedKey,
                                subjectKey = subjectKey,
                                expectedKey = key,
                            )
                            pendingChargesVersion++
                            if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                                setErrorIfLatest(
                                    opId,
                                    opWithKey,
                                    env,
                                    BoundRetryAction.VerifyReconcile(opWithKey, AccountPlanOperation.Refresh),
                                    subject = effectiveSubject,
                                )
                            }
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        showTopUpDialog = false
                    }
                    val env = ambiguousFailureEnvelope(err, "无法确认是否扣款。请先查看账单状态。")
                    idempotency.recordOutcome("charge", target, false, env, ambiguous = true, subjectKey = subjectKey, expectedKey = key)
                    pendingChargesVersion++
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        setErrorIfLatest(
                            opId,
                            op,
                            env,
                            BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                            subject = effectiveSubject,
                        )
                    }
                }
        } finally {
            if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
        }
    }

    suspend fun scheduleTierChange(
        tierId: String?,
        cancel: Boolean,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        if (dialogSubmitting) return
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(
                AccountPlanOperation.ScheduleTierChange(tierId, cancel),
                subject ?: lastObservedSubject,
            )
            return
        }
        val opId = beginOperation()
        val op = AccountPlanOperation.ScheduleTierChange(tierId, cancel)
        val liveSubject = lastObservedSubject
        val effectiveSubject = subject ?: liveSubject
        val capturedEpoch = subjectEpoch
        val subjectMismatch =
            effectiveSubject == null ||
                liveSubject == null ||
                !effectiveSubject.sameSubjectAs(liveSubject) ||
                (previewDialogSubject != null && !previewDialogSubject.sameSubjectAs(liveSubject))
        if (subjectMismatch) {
            clearPreviewDialog()
            rejectStaleSubjectWrite(opId, op)
            return
        }
        if (isSubjectOrgUnverified(effectiveSubject)) {
            clearPreviewDialog()
            rejectUnverifiedOrgIdentity(opId, op, effectiveSubject, action = "schedule", target = tierId.orEmpty())
            return
        }
        if (!cancel && !previewMatchesTier(tierId)) {
            rejectPreviewTargetMismatch(opId, op, effectiveSubject)
            return
        }
        activeSubmitOpId = opId
        dialogSubmitting = true
        try {
            actions
                .scheduleTierChange(tierId, cancel)
                .onSuccess { res ->
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        clearPreviewDialog()
                    }
                    if (!isCurrentVisit(effectiveSubject, capturedEpoch)) return@onSuccess
                    if (res.error != null) {
                        setErrorIfLatest(
                            opId,
                            op,
                            res.error,
                            nonIdempotentWriteEnvelopeErrorRetry(op, res.error),
                            retryAtElapsedMs = computeRetryAtElapsedMs(res.error, clockMs()),
                            subject = effectiveSubject,
                        )
                    } else {
                        refresh(fallbackMessage = "刷新订阅状态失败")
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (isCurrentVisit(effectiveSubject, capturedEpoch)) {
                        clearPreviewDialog()
                        val env = ambiguousFailureEnvelope(err, "预约套餐变更结果未确认，请先刷新核对状态")
                        setErrorIfLatest(
                            opId,
                            op,
                            env,
                            BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                            subject = effectiveSubject,
                        )
                    }
                }
        } finally {
            if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
        }
    }

    suspend fun confirmResumeSubscription(
        currentSubscription: SubscriptionStateSnapshot?,
        subject: BillingSubjectIdentity =
            BillingSubjectIdentity(
                serverLabel = null,
                serverUserId = null,
                orgId = currentSubscription?.orgId?.trim()?.takeIf(String::isNotEmpty),
                orgName = currentSubscription?.orgName?.trim()?.takeIf(String::isNotEmpty),
            ),
    ) {
        if (dialogSubmitting) return
        val expected = resumeConfirmDialog ?: return
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(AccountPlanOperation.ResumeSubscription, lastObservedSubject ?: subject)
            return
        }
        val liveSubject = lastObservedSubject
        val capturedEpoch = subjectEpoch
        if (liveSubject != null && !subject.sameSubjectAs(liveSubject)) {
            resumeConfirmDialog = null
            rejectStaleSubjectWrite(beginOperation(), AccountPlanOperation.ResumeSubscription)
            return
        }
        if (liveSubject != null && isSubjectOrgUnverified(liveSubject)) {
            resumeConfirmDialog = null
            rejectUnverifiedOrgIdentity(
                beginOperation(),
                AccountPlanOperation.ResumeSubscription,
                liveSubject,
                action = "resume",
                target = expected.currentTierId.orEmpty(),
            )
            return
        }
        val live = buildResumeSubscriptionTarget(currentSubscription, subject)
        if (live == null || live.copy(subject = expected.subject) != expected || !live.subject.sameSubjectAs(expected.subject)) {
            resumeConfirmDialog = null
            val opId = beginOperation()
            val env =
                BillingEnvelopeError(
                    code = "stale_target",
                    message = "订阅预约状态已变化，未提交更改，请刷新核对当前方案",
                    policy = BillingRefusalPolicy(BillingRecovery.RETRY),
                )
            setErrorIfLatest(
                opId,
                AccountPlanOperation.Refresh,
                env,
                BoundRetryAction.RetryRead(AccountPlanOperation.Refresh),
                subject = liveSubject,
            )
            return
        }
        val opId = beginOperation()
        val op = AccountPlanOperation.ResumeSubscription
        activeSubmitOpId = opId
        dialogSubmitting = true
        try {
            actions
                .resumeSubscription()
                .onSuccess { res ->
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onSuccess
                    resumeConfirmDialog = null
                    if (res.error != null) {
                        setErrorIfLatest(
                            opId,
                            op,
                            res.error,
                            nonIdempotentWriteEnvelopeErrorRetry(op, res.error),
                            retryAtElapsedMs = computeRetryAtElapsedMs(res.error, clockMs()),
                            subject = liveSubject,
                        )
                    } else {
                        val originalTierId = expected.currentTierId?.trim()?.takeIf(String::isNotEmpty)
                        activeResumeVerification =
                            originalTierId?.let {
                                PendingResumeVerification(
                                    subject = expected.subject,
                                    originalTierId = it,
                                    pendingKind = expected.pendingKind,
                                    pendingTargetTierId = expected.pendingTargetTierId,
                                    pendingTargetTierName = expected.pendingTargetTierName,
                                    confirmed = false,
                                )
                            }
                        resumeVerificationOutcome = ResumeVerificationOutcome.UNCONFIRMED
                        refresh(fallbackMessage = "已提交恢复请求，刷新订阅状态失败", clearPriorError = false)
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onFailure
                    resumeConfirmDialog = null
                    val env = ambiguousFailureEnvelope(err, "恢复订阅结果未确认，请先刷新核对当前方案状态")
                    setErrorIfLatest(
                        opId,
                        op,
                        env,
                        BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                        subject = liveSubject,
                    )
                }
        } finally {
            if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
        }
    }

    suspend fun updateAutoReload(
        enabled: Boolean,
        thresholdUsd: Double?,
        topUpAmountUsd: Double?,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        if (dialogSubmitting) return
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(
                AccountPlanOperation.UpdateAutoReload(enabled, thresholdUsd, topUpAmountUsd),
                subject ?: lastObservedSubject,
            )
            return
        }
        val liveSubject = lastObservedSubject
        val capturedEpoch = subjectEpoch
        if (subject != null && liveSubject != null && !subject.sameSubjectAs(liveSubject)) {
            showAutoReloadDialog = false
            rejectStaleSubjectWrite(
                beginOperation(),
                AccountPlanOperation.UpdateAutoReload(enabled, thresholdUsd, topUpAmountUsd),
            )
            return
        }
        if (liveSubject != null && isSubjectOrgUnverified(liveSubject, action = "auto_reload", target = "$enabled")) {
            showAutoReloadDialog = false
            rejectUnverifiedOrgIdentity(
                beginOperation(),
                AccountPlanOperation.UpdateAutoReload(enabled, thresholdUsd, topUpAmountUsd),
                liveSubject,
                action = "auto_reload",
                target = "$enabled",
            )
            return
        }
        val opId = beginOperation()
        val op = AccountPlanOperation.UpdateAutoReload(enabled, thresholdUsd, topUpAmountUsd)
        activeSubmitOpId = opId
        dialogSubmitting = true
        try {
            actions
                .updateAutoReload(enabled, thresholdUsd, topUpAmountUsd)
                .onSuccess { res ->
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onSuccess
                    showAutoReloadDialog = false
                    if (res.error != null) {
                        setErrorIfLatest(
                            opId,
                            op,
                            res.error,
                            nonIdempotentWriteEnvelopeErrorRetry(op, res.error),
                            subject = liveSubject,
                        )
                    } else {
                        refresh(fallbackMessage = "刷新自动充值设置失败")
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
                    if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onFailure
                    showAutoReloadDialog = false
                    val env = ambiguousFailureEnvelope(err, "保存自动充值设置结果未确认，请先刷新核对状态")
                    setErrorIfLatest(
                        opId,
                        op,
                        env,
                        BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                        subject = liveSubject,
                    )
                }
        } finally {
            if (activeSubmitOpId == opId && subjectEpoch == capturedEpoch) dialogSubmitting = false
        }
    }

    suspend fun updateKeepGoing(
        enabled: Boolean,
        subject: BillingSubjectIdentity? = lastObservedSubject,
    ) {
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(AccountPlanOperation.UpdateKeepGoing(enabled), subject ?: lastObservedSubject)
            return
        }
        val liveSubject = lastObservedSubject
        val capturedEpoch = subjectEpoch
        if (subject != null && liveSubject != null && !subject.sameSubjectAs(liveSubject)) {
            rejectStaleSubjectWrite(beginOperation(), AccountPlanOperation.UpdateKeepGoing(enabled))
            return
        }
        if (liveSubject != null && isSubjectOrgUnverified(liveSubject)) {
            rejectUnverifiedOrgIdentity(
                beginOperation(),
                AccountPlanOperation.UpdateKeepGoing(enabled),
                liveSubject,
                action = "keep_going",
                target = "$enabled",
            )
            return
        }
        val opId = beginOperation()
        val op = AccountPlanOperation.UpdateKeepGoing(enabled)
        actions
            .updateKeepGoingOnCredits(enabled)
            .onSuccess { res ->
                if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onSuccess
                if (res.error != null) {
                    setErrorIfLatest(
                        opId,
                        op,
                        res.error,
                        nonIdempotentWriteEnvelopeErrorRetry(op, res.error),
                        subject = liveSubject,
                    )
                } else {
                    refresh(fallbackMessage = "刷新额度设置失败")
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onFailure
                val env = ambiguousFailureEnvelope(err, "更新余额继续使用设置结果未确认，请先刷新核对状态")
                setErrorIfLatest(
                    opId,
                    op,
                    env,
                    BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                    subject = liveSubject,
                )
            }
    }

    suspend fun provisionFreeTier(subject: BillingSubjectIdentity? = lastObservedSubject) {
        if (isAccountVerificationBlockingWrites) {
            rejectWhileVerifyingAccount(AccountPlanOperation.ProvisionFreeTier, subject ?: lastObservedSubject)
            return
        }
        val liveSubject = lastObservedSubject
        val capturedEpoch = subjectEpoch
        if (subject != null && liveSubject != null && !subject.sameSubjectAs(liveSubject)) {
            rejectStaleSubjectWrite(beginOperation(), AccountPlanOperation.ProvisionFreeTier)
            return
        }
        if (liveSubject != null && isSubjectOrgUnverified(liveSubject)) {
            rejectUnverifiedOrgIdentity(
                beginOperation(),
                AccountPlanOperation.ProvisionFreeTier,
                liveSubject,
                action = "free_tier",
                target = "provision",
            )
            return
        }
        val opId = beginOperation()
        val op = AccountPlanOperation.ProvisionFreeTier
        actions
            .provisionOrClaimFreeTier()
            .onSuccess { res ->
                if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onSuccess
                if (res.error != null) {
                    setErrorIfLatest(
                        opId,
                        op,
                        res.error,
                        nonIdempotentWriteEnvelopeErrorRetry(op, res.error),
                        subject = liveSubject,
                    )
                } else {
                    refresh(fallbackMessage = "刷新体验额度状态失败")
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentVisitOrUnbound(liveSubject, capturedEpoch)) return@onFailure
                val env = ambiguousFailureEnvelope(err, "更新体验额度结果未确认，请先刷新核对状态")
                setErrorIfLatest(
                    opId,
                    op,
                    env,
                    BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                    subject = liveSubject,
                )
            }
    }

    suspend fun retry(boundError: BoundBillingError) {
        if (boundError.operationId != 0L && boundError.operationId != localBoundError?.operationId) return
        if (boundError.retryAtElapsedMs != null && clockMs() < boundError.retryAtElapsedMs) return
        when (val action = boundError.retryAction) {
            BoundRetryAction.None -> Unit
            is BoundRetryAction.RetryRead -> dispatchRead(action.operation)
            is BoundRetryAction.SafeRetryIdempotentWrite ->
                when (val op = action.operation) {
                    is AccountPlanOperation.TopUp ->
                        if (op.subject == null || lastObservedSubject == null || !op.subject.sameSubjectAs(lastObservedSubject)) {
                            rejectStaleSubjectWrite(beginOperation(), op)
                        } else {
                            executeTopUp(op.amountUsd, pinnedKey = op.idempotencyKey, subject = op.subject)
                        }
                    is AccountPlanOperation.UpgradeTier ->
                        if (op.subject == null || lastObservedSubject == null || !op.subject.sameSubjectAs(lastObservedSubject)) {
                            rejectStaleSubjectWrite(beginOperation(), op)
                        } else {
                            executeUpgrade(op.tierId, pinnedKey = op.idempotencyKey, subject = op.subject)
                        }
                    else -> Unit
                }
            is BoundRetryAction.VerifyReconcile -> dispatchRead(action.verifyOperation)
        }
    }

    private suspend fun dispatchRead(operation: AccountPlanOperation) {
        when (operation) {
            AccountPlanOperation.Refresh -> refresh(fallbackMessage = "重试刷新失败")
            is AccountPlanOperation.PreviewTier -> previewTier(operation.tierId)
            is AccountPlanOperation.PollCharge -> pollCharge(operation.chargeId)
            is AccountPlanOperation.OpenPortal -> openPortal(operation.rawUrl)
            AccountPlanOperation.ReconnectNous -> reconnectNous()
            AccountPlanOperation.SignInNous -> signInNous()
            AccountPlanOperation.RequestStepUp -> requestStepUp()
            else -> Unit
        }
    }
}

@Composable
internal fun AccountPlanScreen(
    state: AccountPlanUiState,
    actions: AccountPlanActions,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val pendingStore = remember(context) { BillingPendingVerificationStore(context) }
    val controller =
        remember(actions, pendingStore) {
            val coordinator =
                BillingIdempotencyCoordinator(
                    persist = { snapshot -> pendingStore.save(snapshot) },
                ).apply {
                    restorePendingSnapshot(pendingStore.load())
                }
            AccountPlanOperationController(actions, coordinator)
        }

    val subject = state.billingSubjectIdentity()

    DisposableEffect(controller) {
        onDispose { controller.cancelStepUp() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        controller.onLifecyclePause()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch { controller.verifyOnReturnToSameSubject(subject) }
    }
    LaunchedEffect(state.loading) {
        controller.onOverviewLoadingChanged(state.loading)
    }
    LaunchedEffect(
        state.overview.subscription,
        state.overview.billing?.orgName,
        subject,
        state.subscriptionRefreshFailed,
        state.billingRefreshFailed,
    ) {
        controller.reconcileObservedSubscription(
            state.overview.subscription,
            subject,
            billingOrgName = state.overview.billing?.orgName,
            subscriptionRefreshFailed = state.subscriptionRefreshFailed,
            billingRefreshFailed = state.billingRefreshFailed,
        )
    }

    BackHandler(enabled = LocalPaneBackEnabled.current, onBack = onBack)
    val effectiveBoundError = controller.effectiveBoundError(state, subject)
    val ambiguousOrgNameEntries = controller.ambiguousOrgNamePendingForSubject(subject)
    val ambiguousCharges =
        ambiguousOrgNameEntries
            .filter { it.pendingKind == IdempotencyPendingKind.TRACKED_CHARGE_PENDING && !it.chargeId.isNullOrBlank() }
            .map { entry ->
                BillingChargeStatusResult(
                    ok = true,
                    chargeId = entry.chargeId.orEmpty(),
                    status = "pending",
                    amountUsd = entry.target.toDoubleOrNull(),
                )
            }
    val subjectPendingCharges =
        (controller.pendingChargesForSubject(subject) + ambiguousCharges).distinctBy { it.chargeId }
    val subjectUnconfirmedWrites =
        (
            controller.pendingUnconfirmedWritesForSubject(subject) +
                ambiguousOrgNameEntries.filter { it.pendingKind != IdempotencyPendingKind.TRACKED_CHARGE_PENDING }
        ).distinctBy { "${it.subjectKey}|${it.action}:${it.target}:${it.key}" }
    val pendingUnconfirmedTopUps = subjectUnconfirmedWrites.filter { it.action == "charge" }
    val pendingUnconfirmedUpgrades = subjectUnconfirmedWrites.filter { it.action == "upgrade" }
    val effectiveCharge =
        controller.localChargeStatus?.takeIf { controller.localChargeSubject?.sameSubjectAs(subject) == true }
            ?: subjectPendingCharges.lastOrNull()
    val effectiveUsage =
        remember(state.overview) {
            resolveEffectiveBillingUsage(state.overview)
        }
    val actionsBusy = state.loading || state.busyAction != null || controller.isAccountVerificationBlockingWrites
    val confirmBlocked = actionsBusy || controller.isSubscriptionUnverified
    val showInitialShimmer = state.loading && !state.initialized

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .displayCutoutPadding()
                .imePadding(),
    ) {
        HermesPageTopBar(
            title = stringResource(R.string.parity_account_title),
            onBack = onBack,
        )

        RefreshableContent(
            refreshing = state.loading,
            onRefresh = { scope.launch { controller.refresh() } },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                state.notice?.let { msg ->
                    HermesStateBanner(
                        title = msg,
                        tone = HermesStateTone.Neutral,
                    )
                }

                if (controller.stepUpInProgress) {
                    BillingStepUpCard(
                        verification = controller.activeStepUpVerification,
                        onOpenVerification = {
                            scope.launch { controller.openStepUpVerificationUrl() }
                        },
                        onCancel = { controller.cancelStepUp() },
                    )
                }

                controller.activeUpgradeReceipt?.takeIf { it.subject?.sameSubjectAs(subject) == true }?.let { receipt ->
                    SubscriptionUpgradeReceiptCard(
                        receipt = receipt,
                        onOpenPortal = {
                            scope.launch {
                                controller.openPortal(
                                    rawUrl = receipt.recoveryUrl ?: state.overview.portal.portalUrl,
                                    subject = subject,
                                    tierId = receipt.targetTierId,
                                )
                            }
                        },
                        onRefresh = { scope.launch { controller.refresh() } },
                        onDismiss = { controller.clearUpgradeReceipt() },
                    )
                }

                controller.activeResumeVerification?.takeIf { it.subject.sameSubjectAs(subject) }?.let { pending ->
                    ResumeVerificationCard(
                        pending = pending,
                        outcome = controller.resumeVerificationOutcome ?: ResumeVerificationOutcome.UNCONFIRMED,
                        onRefresh = { scope.launch { controller.refresh() } },
                        onDismiss = { controller.clearResumeVerification() },
                    )
                }

                effectiveBoundError?.let { boundError ->
                    BillingRefusalRecoveryCard(
                        boundError = boundError,
                        onLogin = { scope.launch { controller.signInNous() } },
                        onOpenPortal = {
                            scope.launch {
                                controller.openPortal(
                                    rawUrl = boundError.error.portalUrl ?: state.overview.portal.portalUrl,
                                    subject = subject,
                                    chargeId = (boundError.operation as? AccountPlanOperation.PollCharge)?.chargeId,
                                )
                            }
                        },
                        onReconnect = { scope.launch { controller.reconnectNous() } },
                        onRetry = { scope.launch { controller.retry(boundError) } },
                        onStepUp = { controller.launchStepUp(scope) },
                    )
                }

                when {
                    showInitialShimmer -> AccountPlanLoadingSkeleton()
                    state.overview.isSelfHostedWithoutNous && effectiveBoundError == null ->
                        SelfHostedNeutralCard(
                            onOptionalNousSignIn = { scope.launch { controller.signInNous() } },
                        )
                    !state.overview.isSelfHostedWithoutNous -> {
                        NousAccountHeaderCard(
                            overview = state.overview,
                            displayName = state.accountDisplayName,
                            email = state.accountEmail,
                            serverLabel = state.serverLabel,
                            onSignIn = { scope.launch { controller.signInNous() } },
                            onSignOutCurrentServer = { controller.openSignOutDialog() },
                            onOpenPortal = {
                                scope.launch {
                                    controller.openPortal(state.overview.portal.portalUrl, subject = subject)
                                }
                            },
                        )

                        if (state.overview.isFreeTierAccount) {
                            val freeTier =
                                state.overview.freeTier
                                    ?: FreeTierStatusSnapshot(
                                        supported = true,
                                        active = true,
                                        nudgeText =
                                            state.overview.billing
                                                ?.freeTierModel
                                                ?.let { "当前体验模型: $it" },
                                    )
                            FreeTierStatusCard(
                                freeTier = freeTier,
                                onUpgradeOrClaim = {
                                    if (!freeTier.portalUrl.isNullOrBlank()) {
                                        scope.launch { controller.openPortal(freeTier.portalUrl, subject = subject) }
                                    } else {
                                        scope.launch { controller.provisionFreeTier(subject) }
                                    }
                                },
                            )
                        } else {
                            state.overview.freeTier?.takeIf { it.active || it.welcomeTrial }?.let { freeTier ->
                                FreeTierStatusCard(
                                    freeTier = freeTier,
                                    onUpgradeOrClaim = {
                                        if (!freeTier.portalUrl.isNullOrBlank()) {
                                            scope.launch { controller.openPortal(freeTier.portalUrl, subject = subject) }
                                        } else {
                                            scope.launch { controller.provisionFreeTier(subject) }
                                        }
                                    },
                                )
                            }

                            UsageBarsAndWindowsCard(
                                usage = effectiveUsage,
                                keepGoingOnCredits = state.overview.billing?.keepGoingOnCredits,
                                busy = actionsBusy,
                                onToggleKeepGoing = { enabled ->
                                    scope.launch { controller.updateKeepGoing(enabled, subject) }
                                },
                            )

                            BillingControlsCard(
                                billing = state.overview.billing,
                                activeCharge = effectiveCharge,
                                pendingCharges = subjectPendingCharges,
                                pendingUnconfirmedTopUps = pendingUnconfirmedTopUps,
                                busy = actionsBusy,
                                onTopUp = { controller.openTopUpDialog() },
                                onEditAutoReload = { controller.openAutoReloadDialog() },
                                onOpenPortal = {
                                    scope.launch {
                                        controller.openPortal(
                                            rawUrl = state.overview.billing?.portalUrl ?: state.overview.portal.portalUrl,
                                            subject = subject,
                                            chargeId = null,
                                        )
                                    }
                                },
                                onPollCharge = { chargeId ->
                                    scope.launch { controller.pollCharge(chargeId, subject) }
                                },
                                onRefresh = {
                                    scope.launch { controller.refresh() }
                                },
                            )

                            SubscriptionPlansCard(
                                subscription = state.overview.subscription,
                                isAnonymousFreeTier = state.overview.isFreeTierAccount,
                                pendingUnconfirmedUpgrades = pendingUnconfirmedUpgrades,
                                busy = actionsBusy,
                                onPreviewTier = { tierId ->
                                    scope.launch { controller.previewTier(tierId, subject) }
                                },
                                onFirstSubscribeTier = { tierId ->
                                    val subscribeUrl =
                                        buildManageSubscriptionSubscribeUrl(
                                            subscription = state.overview.subscription,
                                            tierId = tierId,
                                            fallbackPortalBaseUrl = state.overview.portal.portalUrl,
                                        )
                                    if (subscribeUrl != null) {
                                        scope.launch {
                                            controller.openPortal(
                                                rawUrl = subscribeUrl.toString(),
                                                subject = subject,
                                                tierId = tierId,
                                                chargeId = null,
                                            )
                                        }
                                    }
                                },
                                onRequestResumeSubscription = { subscription ->
                                    controller.openResumeDialog(subscription, subject)
                                },
                                onManageInPortal = {
                                    scope.launch {
                                        controller.openPortal(
                                            rawUrl = state.overview.subscription?.portalUrl ?: state.overview.portal.portalUrl,
                                            subject = subject,
                                            chargeId = null,
                                        )
                                    }
                                },
                                onRefresh = {
                                    scope.launch { controller.refresh() }
                                },
                            )
                        }
                    }
                }

                // Explicitly separate Hosted Cloud & third-party Model Provider Quotas from Nous Plan credits.
                SeparatedResourcesBoundaryCard(overview = state.overview)

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    controller.previewDialog?.let { preview ->
        SubscriptionPreviewDialog(
            preview = preview,
            requestedTierId = controller.previewDialogRequestedTierId,
            submitting = controller.dialogSubmitting,
            confirmBlocked = confirmBlocked,
            onDismiss = { controller.dismissPreviewDialog() },
            onConfirmUpgrade = { targetId ->
                scope.launch {
                    controller.executeUpgrade(targetId, subject = controller.previewDialogSubject ?: subject)
                }
            },
            onScheduleDowngrade = { targetId ->
                scope.launch {
                    controller.scheduleTierChange(targetId, cancel = false, subject = controller.previewDialogSubject ?: subject)
                }
            },
        )
    }

    controller.resumeConfirmDialog?.let { target ->
        HermesConfirmDialog(
            title = resumeSubscriptionDialogTitle(target),
            impact = resumeSubscriptionImpact(target),
            confirmLabel = if (controller.dialogSubmitting) "提交中…" else "确认恢复续费",
            cancelLabel = "取消",
            confirmEnabled = !controller.dialogSubmitting && !confirmBlocked,
            onConfirm = { scope.launch { controller.confirmResumeSubscription(state.overview.subscription, subject) } },
            onDismiss = { controller.dismissResumeDialog() },
            properties =
                DialogProperties(
                    dismissOnBackPress = !controller.dialogSubmitting,
                    dismissOnClickOutside = !controller.dialogSubmitting,
                ),
        )
    }

    if (controller.showTopUpDialog) {
        OneTimeTopUpDialog(
            billing = state.overview.billing,
            submitting = controller.dialogSubmitting,
            confirmBlocked = confirmBlocked || controller.isBillingRefreshStale,
            onDismiss = { controller.dismissTopUpDialog() },
            onConfirm = { amount -> scope.launch { controller.executeTopUp(amount, subject = subject) } },
        )
    }

    if (controller.showAutoReloadDialog) {
        AutoReloadConfigDialog(
            initial = state.overview.billing?.autoReload ?: BillingAutoReloadConfig(),
            submitting = controller.dialogSubmitting,
            confirmBlocked = confirmBlocked || controller.isBillingRefreshStale,
            onDismiss = { controller.dismissAutoReloadDialog() },
            onSave = { enabled, threshold, amount ->
                scope.launch { controller.updateAutoReload(enabled, threshold, amount, subject) }
            },
        )
    }

    if (controller.showSignOutServerDialog) {
        HermesConfirmDialog(
            title = "退出此服务器？",
            impact = signOutCurrentServerImpact(state.serverLabel),
            confirmLabel = "确认退出",
            cancelLabel = "取消",
            destructive = true,
            onConfirm = { scope.launch { controller.signOutCurrentServer() } },
            onDismiss = { controller.dismissSignOutDialog() },
        )
    }
}

@Composable
private fun AccountPlanLoadingSkeleton() {
    val scheme = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(16.dp)
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        HermesShimmerCard(lines = 2, showLeadingCircle = true)
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(scheme.surfaceContainerLow, cardShape)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.36f).height(14.dp), shape = RoundedCornerShape(6.dp))
            HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(8.dp), shape = RoundedCornerShape(4.dp))
            HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(8.dp), shape = RoundedCornerShape(4.dp))
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.54f).height(11.dp), shape = RoundedCornerShape(6.dp))
        }
        HermesShimmerCard(lines = 3)
        HermesShimmerList(count = 2, lines = 3)
    }
}

@Composable
private fun SelfHostedNeutralCard(onOptionalNousSignIn: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "自托管 / 本地模式",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
            )
            HermesTonalBadge(text = "无需 Nous 登录", tone = HermesBadgeTone.Success, tabular = false)
        }
        Text(
            text = "你当前连接的是自托管或本机 Hermes 实例，可直接使用自有 AI 提供商密钥与本地模型，不会强制登录 Nous 账号。",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        HermesButton(
            text = "连接 Nous 账号（可选）",
            onClick = onOptionalNousSignIn,
            style = HermesButtonStyle.Tonal,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NousAccountHeaderCard(
    overview: AccountPlanOverview,
    displayName: String?,
    email: String?,
    serverLabel: String?,
    onSignIn: () -> Unit,
    onSignOutCurrentServer: () -> Unit,
    onOpenPortal: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isFreeTier = overview.isFreeTierAccount
    val isNousLoggedIn = overview.isNousLoggedIn
    val resolvedName =
        overview.billing?.orgName?.takeIf(String::isNotBlank)
            ?: overview.subscription?.orgName?.takeIf(String::isNotBlank)
            ?: displayName?.takeIf { isNousLoggedIn && it.isNotBlank() }
    val statusBadge =
        when {
            isFreeTier -> "Free 试用" to HermesBadgeTone.Tertiary
            isNousLoggedIn -> (overview.usage.planName ?: "已登录 Nous") to HermesBadgeTone.Primary
            else -> "未登录" to HermesBadgeTone.Neutral
        }
    val headingText =
        when {
            isFreeTier -> "Nous 免费体验账号"
            !isNousLoggedIn -> "未连接 Nous 账号"
            else -> resolvedName ?: "Nous 账号"
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = headingText,
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.onSurface,
                )
                if (isFreeTier) {
                    overview.billing?.freeTierModel?.takeIf(String::isNotBlank)?.let { model ->
                        Text("体验模型: $model", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                } else if (isNousLoggedIn) {
                    email?.takeIf(String::isNotBlank)?.let { addr ->
                        Text(addr, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                    overview.usage.renewsDisplay?.let { renew ->
                        Text("续费 / 重置: $renew", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
                serverLabel?.takeIf(String::isNotBlank)?.let { label ->
                    Text("当前服务器: $label", fontSize = 11.sp, color = scheme.onSurfaceVariant)
                }
            }
            HermesTonalBadge(text = statusBadge.first, tone = statusBadge.second, tabular = false)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!isNousLoggedIn || isFreeTier) {
                HermesButton(
                    text = if (isFreeTier) "登录正式账号" else "登录 Nous",
                    onClick = onSignIn,
                    style = HermesButtonStyle.Primary,
                )
            } else {
                HermesButton(
                    text = "管理 Portal",
                    onClick = onOpenPortal,
                    style = HermesButtonStyle.Tonal,
                    leadingIcon = AppIconName.Browser,
                )
                HermesButton(
                    text = "退出此服务器",
                    onClick = onSignOutCurrentServer,
                    style = HermesButtonStyle.Text,
                )
            }
        }
    }
}

@Composable
private fun FreeTierStatusCard(
    freeTier: FreeTierStatusSnapshot,
    onUpgradeOrClaim: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.tertiaryContainer.copy(alpha = 0.45f))
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Free Tier 体验额度", style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
            HermesTonalBadge(
                text = if (freeTier.limitReached) "额度已用尽" else "体验中",
                tone = if (freeTier.limitReached) HermesBadgeTone.Warning else HermesBadgeTone.Tertiary,
                tabular = false,
            )
        }
        freeTier.remainingDisplay?.let {
            Text("剩余体验额度: $it", style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
        }
        freeTier.nudgeText?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        HermesButton(
            text = if (freeTier.limitReached) "升级套餐" else "查看升级选项",
            onClick = onUpgradeOrClaim,
            style = HermesButtonStyle.Tonal,
        )
    }
}

@Immutable
internal data class UsageCardDisplayState(
    val showUnavailableNotice: Boolean,
    val showKeepGoingToggle: Boolean,
)

internal fun usageCardDisplayState(
    usage: BillingUsageModel,
    keepGoingOnCredits: Boolean?,
): UsageCardDisplayState =
    UsageCardDisplayState(
        showUnavailableNotice = !usage.available && usage.usageWindows.isEmpty(),
        showKeepGoingToggle = keepGoingOnCredits != null,
    )

@Composable
private fun UsageBarsAndWindowsCard(
    usage: BillingUsageModel,
    keepGoingOnCredits: Boolean?,
    busy: Boolean,
    onToggleKeepGoing: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val display = usageCardDisplayState(usage, keepGoingOnCredits)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("套餐与充值额度", style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
            usage.totalSpendableDisplay?.let { total ->
                HermesTonalBadge(text = "可用 $total", tone = HermesBadgeTone.Success)
            }
        }

        if (display.showUnavailableNotice) {
            Text(
                text = "当前暂无可用额度读数（服务端未返回账单视图，可点击「管理 Portal」查看）。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        } else {
            usage.planBar?.let { bar ->
                DollarUsageBarRow(title = stringResource(R.string.parity_account_plan_credits), bar = bar)
            }
            usage.topupBar?.let { bar ->
                DollarUsageBarRow(title = stringResource(R.string.parity_account_topup_credits), bar = bar)
            }

            if (usage.usageWindows.isNotEmpty()) {
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                Text("用量窗口", style = MaterialTheme.typography.labelLarge, color = scheme.onSurface)
                usage.usageWindows.forEach { window ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(window.label, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
                            Text(
                                text = "已用 ${String.format(Locale.ROOT, "%.0f", window.usedPercent)}%",
                                style = MaterialTheme.typography.labelSmall.tabular(),
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { (window.usedPercent / 100.0).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp)),
                            trackColor = scheme.surfaceContainerHighest,
                        )
                        window.resetsAt?.let { reset ->
                            Text("重置时间: ${taskTimestamp(reset)}", fontSize = 11.sp, color = scheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }

        if (display.showKeepGoingToggle && keepGoingOnCredits != null) {
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("窗口用尽后继续使用充值余额", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
                    Text("开启后将在窗口限额耗尽时自动改用充值余额继续运行", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                Switch(
                    checked = keepGoingOnCredits,
                    onCheckedChange = onToggleKeepGoing,
                    enabled = !busy,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            }
        }
    }
}

@Composable
private fun DollarUsageBarRow(
    title: String,
    bar: UsageBarModel,
) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
            Text(
                text = "剩 ${bar.remainingDisplay} / ${bar.totalDisplay}",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
        }
        LinearProgressIndicator(
            progress = { bar.fillFraction },
            modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
            trackColor = scheme.surfaceContainerHighest,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("已消耗 ${bar.spentDisplay}", fontSize = 11.sp, color = scheme.onSurfaceVariant)
            bar.pctUsed?.let { pct ->
                Text("$pct%", fontSize = 11.sp, color = scheme.onSurfaceVariant)
            }
        }
    }
}

private fun localizeChargeStatus(raw: String?): String =
    when (raw?.trim()?.lowercase()) {
        null, "", "pending", "processing" -> "处理中"
        "settled" -> "已入账"
        "succeeded", "paid", "complete", "completed" -> "已完成"
        "failed", "error" -> "失败"
        "canceled", "cancelled" -> "已取消"
        else -> raw
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BillingControlsCard(
    billing: BillingStateSnapshot?,
    activeCharge: BillingChargeStatusResult?,
    pendingCharges: List<BillingChargeStatusResult> = emptyList(),
    pendingUnconfirmedTopUps: List<TrackedIdempotencyEntry> = emptyList(),
    busy: Boolean,
    onTopUp: () -> Unit,
    onEditAutoReload: () -> Unit,
    onOpenPortal: () -> Unit,
    onPollCharge: (String) -> Unit,
    onRefresh: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val capability = resolveBillingChargeCapability(billing)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("充值、自动续充与月度上限", style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)

        billing?.monthlySpend?.let { spend ->
            val spentText =
                spend.spentDisplay?.takeIf(String::isNotBlank)
                    ?: spend.currentMonthSpendUsd?.let { String.format(Locale.ROOT, "$%.2f", it) }
                    ?: "暂无"
            val baseCap =
                spend.limitDisplay?.takeIf(String::isNotBlank)
                    ?: spend.monthlyCapUsd?.let { String.format(Locale.ROOT, "$%.2f", it) }
                    ?: "未设上限"
            val capText = if (spend.isDefaultCeiling) "$baseCap（默认上限）" else baseCap
            Text("当月消费: $spentText · 月度支出上限: $capText", style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
            spend.capProgressFraction?.let { frac ->
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp)),
                    trackColor = scheme.surfaceContainerHighest,
                )
            }
        }

        if (billing != null) {
            Text(
                text = formatPaymentMethodLabel(billing.paymentMethod),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }

        billing?.autoReload?.let { reload ->
            val desc =
                if (reload.enabled) {
                    val th = reload.thresholdUsd?.let { String.format(Locale.ROOT, "$%.2f", it) } ?: "未设置"
                    val amt = reload.topUpAmountUsd?.let { String.format(Locale.ROOT, "$%.2f", it) } ?: "未设置"
                    "自动充值已开启：余额低于 $th 时自动补至 $amt"
                } else {
                    reload.disabledReason ?: "自动充值未开启"
                }
            Text(desc, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }

        if (!capability.canChargeInApp && capability.reason != null) {
            Text(
                text = capability.reason,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }

        val displayedCharges =
            buildList {
                activeCharge?.let(::add)
                for (pending in pendingCharges) {
                    if (none { it.chargeId == pending.chargeId }) add(pending)
                }
            }
        displayedCharges.forEach { charge ->
            val amountLabel = charge.amountUsd?.let { String.format(Locale.ROOT, "$%.2f · ", it) }.orEmpty()
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(scheme.surfaceContainer)
                        .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "充值状态: $amountLabel${localizeChargeStatus(charge.status)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                    )
                    if (!isTerminalChargeStatus(charge.status) || charge.error != null) {
                        HermesButton(
                            text = "查询状态",
                            onClick = { onPollCharge(charge.chargeId) },
                            style = HermesButtonStyle.Text,
                        )
                    }
                }
                if (isChargeFailedStatus(charge.status)) {
                    Text(
                        text = localizeChargeFailureReason(charge.reason),
                        fontSize = 11.sp,
                        color = scheme.error,
                    )
                }
            }
        }

        pendingUnconfirmedTopUps.forEach { entry ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(LocalHermesSemanticColors.current.warningContainer)
                        .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "充值请求待核对: $${entry.target} · 结果尚未确认，请先刷新账单状态",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalHermesSemanticColors.current.onWarningContainer,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = "刷新核对",
                    onClick = onRefresh,
                    style = HermesButtonStyle.Text,
                )
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            HermesButton(
                text = "一次性充值",
                onClick = onTopUp,
                enabled = capability.canChargeInApp && !busy,
                style = HermesButtonStyle.Primary,
            )
            HermesButton(
                text = stringResource(R.string.parity_account_auto_reload),
                onClick = onEditAutoReload,
                enabled = capability.canChargeInApp && !busy,
                style = HermesButtonStyle.Tonal,
            )
            HermesButton(
                text = "Portal 账单",
                onClick = onOpenPortal,
                style = HermesButtonStyle.Text,
            )
        }
    }
}

@Composable
private fun SubscriptionPlansCard(
    subscription: SubscriptionStateSnapshot?,
    isAnonymousFreeTier: Boolean = false,
    pendingUnconfirmedUpgrades: List<TrackedIdempotencyEntry> = emptyList(),
    busy: Boolean,
    onPreviewTier: (String) -> Unit,
    onFirstSubscribeTier: (String) -> Unit = {},
    onRequestResumeSubscription: (SubscriptionStateSnapshot?) -> Unit,
    onManageInPortal: () -> Unit,
    onRefresh: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val canResume = buildResumeSubscriptionTarget(subscription) != null
    val firstSubscribeMode = isFormalPersonalFreeFirstSubscribe(subscription, isAnonymousFreeTier)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("订阅套餐比较与管理", style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
            HermesButton(
                text = "Portal 管理",
                onClick = onManageInPortal,
                style = HermesButtonStyle.Text,
            )
        }

        pendingUnconfirmedUpgrades.forEach { entry ->
            val tierLabel =
                subscription
                    ?.tiers
                    ?.firstOrNull { it.id == entry.target }
                    ?.name
                    ?: entry.target
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(LocalHermesSemanticColors.current.warningContainer)
                        .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "升级请求待核对: $tierLabel · 结果尚未确认，请先刷新订阅状态",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalHermesSemanticColors.current.onWarningContainer,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = "刷新核对",
                    onClick = onRefresh,
                    style = HermesButtonStyle.Text,
                )
            }
        }

        subscription?.pendingChange?.let { pending ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(LocalHermesSemanticColors.current.warningContainer)
                        .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = pendingChangeBannerTitle(pending),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = LocalHermesSemanticColors.current.onWarningContainer,
                    )
                    pending.effectiveAt?.let { eff ->
                        Text(
                            text = "生效时间: ${taskTimestamp(eff)}",
                            fontSize = 11.sp,
                            color = LocalHermesSemanticColors.current.onWarningContainer,
                        )
                    }
                }
                HermesButton(
                    text = pendingChangeActionLabel(pending),
                    onClick = { onRequestResumeSubscription(subscription) },
                    style = HermesButtonStyle.Tonal,
                    enabled = canResume && !busy,
                )
            }
        }

        val tiers = subscription?.tiers.orEmpty()
        if (tiers.isEmpty()) {
            Text(
                text = "暂无套餐目录，可点击「Portal 管理」查看完整方案。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            return
        }

        tiers.forEach { tier ->
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(scheme.surfaceContainer)
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(tier.name, style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
                        if (tier.isCurrent) {
                            HermesTonalBadge(text = "当前方案", tone = HermesBadgeTone.Primary, tabular = false)
                        } else if (tier.isRecommended) {
                            HermesTonalBadge(text = "推荐", tone = HermesBadgeTone.Success, tabular = false)
                        }
                    }
                    Text(tier.priceDisplay, style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                }
                tier.monthlyCreditsDisplay?.let { credits ->
                    Text("月度额度: $credits", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                if (tier.features.isNotEmpty()) {
                    Text(
                        text = tier.features.joinToString(" · "),
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
                if (!tier.isCurrent) {
                    if (firstSubscribeMode) {
                        HermesButton(
                            text = "前往 Portal 订阅",
                            onClick = { onFirstSubscribeTier(tier.id) },
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            leadingIcon = AppIconName.Browser,
                        )
                    } else {
                        HermesButton(
                            text = "预览变更与报价",
                            onClick = { onPreviewTier(tier.id) },
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
internal fun upgradeReceiptDisplayState(receipt: SubscriptionUpgradeReceipt): Pair<String, Boolean> {
    val bodyMessage =
        if (receipt.confirmedBySubscriptionState &&
            receipt.outcome in
            setOf(
                SubscriptionUpgradeOutcomeKind.COMPLETED,
                SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION,
                SubscriptionUpgradeOutcomeKind.UNCONFIRMED,
            )
        ) {
            val label = receipt.targetTierName?.takeIf(String::isNotBlank) ?: receipt.targetTierId
            "已确认当前方案为 $label。"
        } else {
            receipt.message
        }
    val showPortalVerify =
        !receipt.confirmedBySubscriptionState &&
            receipt.recoveryUrl != null &&
            (
                receipt.outcome == SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION ||
                    receipt.outcome == SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED
            )
    return bodyMessage to showPortalVerify
}

@Composable
private fun SubscriptionUpgradeReceiptCard(
    receipt: SubscriptionUpgradeReceipt,
    onOpenPortal: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val needsAttention =
        !receipt.confirmedBySubscriptionState &&
            (
                receipt.outcome == SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION ||
                    receipt.outcome == SubscriptionUpgradeOutcomeKind.UNCONFIRMED
            )
    val containerColor =
        when {
            receipt.confirmedBySubscriptionState -> scheme.primaryContainer.copy(alpha = 0.55f)
            receipt.outcome == SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED -> semantic.dangerContainer
            receipt.outcome == SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION ||
                receipt.outcome == SubscriptionUpgradeOutcomeKind.UNCONFIRMED -> semantic.warningContainer
            else -> scheme.primaryContainer.copy(alpha = 0.55f)
        }
    val contentColor =
        when {
            receipt.confirmedBySubscriptionState -> scheme.onPrimaryContainer
            receipt.outcome == SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED -> semantic.onDangerContainer
            receipt.outcome == SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION ||
                receipt.outcome == SubscriptionUpgradeOutcomeKind.UNCONFIRMED -> semantic.onWarningContainer
            else -> scheme.onPrimaryContainer
        }
    val (bodyMessage, showPortalVerify) = upgradeReceiptDisplayState(receipt)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(containerColor)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = receipt.targetTierName?.takeIf(String::isNotBlank)?.let { "订阅升级回执 · $it" } ?: "订阅升级回执",
                style = MaterialTheme.typography.titleSmall,
                color = contentColor,
            )
            if (receipt.confirmedBySubscriptionState) {
                HermesTonalBadge(text = "已确认", tone = HermesBadgeTone.Success, tabular = false)
            } else if (needsAttention) {
                HermesTonalBadge(text = "待确认", tone = HermesBadgeTone.Warning, tabular = false)
            }
        }
        Text(
            text = bodyMessage,
            style = MaterialTheme.typography.bodySmall,
            color = contentColor,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showPortalVerify) {
                HermesButton(
                    text = "前往 Portal 完成验证",
                    onClick = onOpenPortal,
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Browser,
                )
            }
            if (!receipt.confirmedBySubscriptionState) {
                HermesButton(
                    text = "刷新确认状态",
                    onClick = onRefresh,
                    style = HermesButtonStyle.Tonal,
                )
            }
            HermesButton(
                text = "关闭",
                onClick = onDismiss,
                style = HermesButtonStyle.Text,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResumeVerificationCard(
    pending: PendingResumeVerification,
    outcome: ResumeVerificationOutcome,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val confirmed = outcome == ResumeVerificationOutcome.CONFIRMED
    val containerColor = if (confirmed) scheme.primaryContainer.copy(alpha = 0.55f) else semantic.warningContainer
    val contentColor = if (confirmed) scheme.onPrimaryContainer else semantic.onWarningContainer
    val badge =
        when (outcome) {
            ResumeVerificationOutcome.CONFIRMED -> "已确认" to HermesBadgeTone.Success
            ResumeVerificationOutcome.SUBJECT_MISMATCH -> "待核对" to HermesBadgeTone.Neutral
            ResumeVerificationOutcome.STILL_PENDING,
            ResumeVerificationOutcome.UNCONFIRMED,
            -> "待确认" to HermesBadgeTone.Warning
        }
    val message =
        when (outcome) {
            ResumeVerificationOutcome.CONFIRMED ->
                "已确认 ${pending.originalTierId} 恢复后续自动续费。"
            ResumeVerificationOutcome.STILL_PENDING ->
                "订阅预约仍未清除，尚未确认自动续费已恢复。"
            ResumeVerificationOutcome.SUBJECT_MISMATCH ->
                "当前实例、账号或组织已变化，未核验原恢复请求。"
            ResumeVerificationOutcome.UNCONFIRMED ->
                "已提交恢复请求，暂未在订阅状态中确认自动续费已恢复。"
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(containerColor)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("恢复续费核验状态", style = MaterialTheme.typography.titleSmall, color = contentColor)
            HermesTonalBadge(text = badge.first, tone = badge.second, tabular = false)
        }
        Text(text = message, style = MaterialTheme.typography.bodySmall, color = contentColor)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!confirmed && outcome != ResumeVerificationOutcome.SUBJECT_MISMATCH) {
                HermesButton(text = "刷新确认状态", onClick = onRefresh, style = HermesButtonStyle.Tonal)
            }
            HermesButton(text = "关闭", onClick = onDismiss, style = HermesButtonStyle.Text)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BillingStepUpCard(
    verification: BillingStepUpVerification?,
    onOpenVerification: () -> Unit,
    onCancel: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(scheme.primaryContainer.copy(alpha = 0.65f))
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "正在等待账单权限验证",
            style = MaterialTheme.typography.titleSmall,
            color = scheme.onPrimaryContainer,
        )
        if (verification == null) {
            Text(
                text = "正在连接 Nous 验证服务，请稍候…",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onPrimaryContainer,
            )
        } else {
            verification.userCode?.let { code ->
                Text(
                    text = "验证码: $code",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onPrimaryContainer,
                )
            }
            Text(
                text = "请在浏览器中核对并完成授权确认，完成后此页将自动更新。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onPrimaryContainer,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (verification != null) {
                HermesButton(
                    text = "打开验证页面",
                    onClick = onOpenVerification,
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Browser,
                )
            }
            HermesButton(
                text = "取消验证",
                onClick = onCancel,
                style = HermesButtonStyle.Tonal,
            )
        }
    }
}

@Composable
private fun BillingRefusalRecoveryCard(
    boundError: BoundBillingError,
    onLogin: () -> Unit,
    onOpenPortal: () -> Unit,
    onReconnect: () -> Unit,
    onRetry: () -> Unit,
    onStepUp: () -> Unit,
) {
    val error = boundError.error
    val semantic = LocalHermesSemanticColors.current
    val retryWaitHint = rememberServerRetryHint(boundError.retryAtElapsedMs)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(semantic.dangerContainer)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = error.message,
            style = MaterialTheme.typography.bodyMedium,
            color = semantic.onDangerContainer,
        )
        if (boundError.requiresVerification) {
            Text(
                text = "提示：若先前已提交变更或扣费，请先刷新确认结算状态，避免重复操作。",
                fontSize = 11.sp,
                color = semantic.onDangerContainer,
            )
        } else if (boundError.isSafeIdempotentWriteRetry) {
            Text(
                text = "本次请求未完成；等待结束后可使用原请求重试。",
                fontSize = 11.sp,
                color = semantic.onDangerContainer,
            )
        }
        when (error.policy.recovery) {
            BillingRecovery.LOGIN ->
                HermesButton(text = "重新登录 Nous", onClick = onLogin, style = HermesButtonStyle.Primary)
            BillingRecovery.PORTAL ->
                HermesButton(
                    text = stringResource(R.string.parity_account_open_portal),
                    onClick = onOpenPortal,
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Browser,
                )
            BillingRecovery.RECONNECT ->
                HermesButton(text = "重新连接 Nous 授权", onClick = onReconnect, style = HermesButtonStyle.Primary)
            BillingRecovery.RETRY ->
                retryButtonLabel(boundError)?.let { label ->
                    HermesButton(
                        text = retryWaitHint ?: label,
                        enabled = retryWaitHint == null,
                        onClick = onRetry,
                        style = HermesButtonStyle.Tonal,
                    )
                }
            BillingRecovery.STEP_UP ->
                HermesButton(
                    text = stringResource(R.string.parity_account_step_up),
                    onClick = onStepUp,
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Shield,
                )
            BillingRecovery.NONE -> Unit
        }
    }
}

@Composable
private fun SeparatedResourcesBoundaryCard(overview: AccountPlanOverview) {
    val scheme = MaterialTheme.colorScheme
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(overview.providerQuotas) {
        while (true) {
            now = System.currentTimeMillis()
            val next =
                overview.providerQuotas.values
                    .mapNotNull { it.nextUpdate(now) }
                    .minOrNull() ?: break
            delay((next - now).coerceAtLeast(1L))
        }
    }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("独立资源与第三方提供商额度", style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)
        Text(
            text = "Hosted Cloud 托管实例: 共 ${overview.hostedCloudMachineCount} 台（运行中 ${overview.hostedCloudRunningCount} 台），与订阅余额分开计费管理。",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        if (overview.providerQuotas.isEmpty()) {
            Text(
                text = "第三方模型提供商额度: 暂无已读取的提供商配额窗口（OpenAI Codex / Anthropic OAuth / OpenRouter 等额度各自独立计算）。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        } else {
            overview.providerQuotas.forEach { (slug, quota) ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = localizeAnalyticsProvider(slug),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurface,
                    )
                    quota.describe(now).forEach { line ->
                        Text(
                            text = line,
                            fontSize = 11.sp,
                            style = MaterialTheme.typography.bodySmall.tabular(),
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Immutable
internal data class SubscriptionPreviewDialogState(
    val targetTierId: String?,
    val targetMatchesRequest: Boolean,
    val confirmEnabled: Boolean,
    val amountSummary: String?,
    val mismatchWarning: String?,
)

internal fun subscriptionPreviewDialogState(
    preview: SubscriptionPreviewResult,
    requestedTierId: String?,
    submitting: Boolean,
): SubscriptionPreviewDialogState {
    val classified = classifySubscriptionPreviewEffect(preview.effect)
    val targetId = preview.targetTierId?.trim()?.takeIf(String::isNotEmpty)
    val expectedId = requestedTierId?.trim()?.takeIf(String::isNotEmpty)
    val targetMatches = targetId != null && (expectedId == null || targetId == expectedId)
    val amountSummary =
        when {
            preview.amountDueNowCents != null ->
                "本次应付差额: ${String.format(Locale.ROOT, "$%.2f", preview.amountDueNowCents / 100.0)}"
            classified.isChargeNow && targetMatches ->
                "本次应付差额: 按比例立即结算（具体金额以账单实付为准）"
            else -> null
        }
    val mismatchWarning =
        if (!targetMatches) {
            "报价目标与所选方案不一致，已禁止提交，请刷新后重试。"
        } else {
            null
        }
    return SubscriptionPreviewDialogState(
        targetTierId = targetId,
        targetMatchesRequest = targetMatches,
        confirmEnabled = !submitting && targetMatches && classified.actionable,
        amountSummary = amountSummary,
        mismatchWarning = mismatchWarning,
    )
}

@Composable
private fun SubscriptionPreviewDialog(
    preview: SubscriptionPreviewResult,
    requestedTierId: String?,
    submitting: Boolean,
    confirmBlocked: Boolean = false,
    onDismiss: () -> Unit,
    onConfirmUpgrade: (String) -> Unit,
    onScheduleDowngrade: (String) -> Unit,
) {
    val classified = classifySubscriptionPreviewEffect(preview.effect)
    val dialogState = subscriptionPreviewDialogState(preview, requestedTierId, submitting)
    val targetId = dialogState.targetTierId
    HermesConfirmDialog(
        title = "确认套餐变更",
        confirmLabel = if (submitting) "提交中…" else classified.confirmLabel,
        confirmEnabled = dialogState.confirmEnabled && !confirmBlocked,
        onConfirm = {
            if (targetId != null && dialogState.targetMatchesRequest && classified.actionable) {
                if (classified.isChargeNow) onConfirmUpgrade(targetId) else onScheduleDowngrade(targetId)
            }
        },
        onDismiss = { if (!submitting) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !submitting, dismissOnClickOutside = !submitting),
        body = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("目标方案: ${preview.targetTierName ?: targetId.orEmpty()}", style = MaterialTheme.typography.bodyMedium)
                dialogState.mismatchWarning?.let { warning ->
                    Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Text(
                    text = classified.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                preview.monthlyCreditsDelta?.let {
                    Text("月度额度变化: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                dialogState.amountSummary?.let { summary ->
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                preview.effectiveAt?.let { eff ->
                    Text(
                        text = "生效时间: ${taskTimestamp(eff)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                preview.reason?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OneTimeTopUpDialog(
    billing: BillingStateSnapshot?,
    submitting: Boolean,
    confirmBlocked: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (Double) -> Unit,
) {
    val presets = remember(billing) { resolveSelectableChargePresets(billing) }
    var selectedText by remember(billing) {
        mutableStateOf(
            presets.firstOrNull()?.amountUsd?.let(::formatUsdInput)
                ?: billing?.minChargeUsd?.let(::formatUsdInput)
                ?: "",
        )
    }
    var error by remember { mutableStateOf<String?>(null) }

    HermesConfirmDialog(
        title = "一次性购买充值额度",
        confirmLabel = if (submitting) "提交中…" else "确认充值",
        confirmEnabled = !submitting && !confirmBlocked,
        onConfirm = {
            val validation = validateTopUpAmount(selectedText, billing?.minChargeUsd, billing?.maxChargeUsd)
            val validAmount = validation.validAmountUsd
            if (validAmount == null) {
                error = validation.error ?: "请输入有效的美元充值金额"
                return@HermesConfirmDialog
            }
            onConfirm(validAmount)
        },
        onDismiss = { if (!submitting) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !submitting, dismissOnClickOutside = !submitting),
        body = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = formatPaymentMethodLabel(billing?.paymentMethod),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (presets.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        presets.forEach { preset ->
                            HermesFilterChip(
                                label = preset.display,
                                selected = selectedText.trim().removePrefix("$").toDoubleOrNull() == preset.amountUsd,
                                enabled = !submitting,
                                onClick = {
                                    selectedText = formatUsdInput(preset.amountUsd)
                                    error = null
                                },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = selectedText,
                    onValueChange = {
                        selectedText = it
                        error = null
                    },
                    enabled = !submitting,
                    label = { Text("金额 (USD)") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                val minUsd = billing?.minChargeUsd
                val maxUsd = billing?.maxChargeUsd
                if (minUsd != null || maxUsd != null) {
                    val rangeText =
                        when {
                            minUsd != null && maxUsd != null -> "允许范围: ${formatUsdDisplay(minUsd)} – ${formatUsdDisplay(maxUsd)}"
                            minUsd != null -> "最低充值: ${formatUsdDisplay(minUsd)}"
                            else -> "最高充值: ${formatUsdDisplay(maxUsd!!)}"
                        }
                    Text(
                        text = rangeText,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
    )
}

@Composable
private fun AutoReloadConfigDialog(
    initial: BillingAutoReloadConfig,
    submitting: Boolean,
    confirmBlocked: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (enabled: Boolean, thresholdUsd: Double?, topUpAmountUsd: Double?) -> Unit,
) {
    var enabled by remember(initial) { mutableStateOf(initial.enabled) }
    var threshold by remember(initial) { mutableStateOf(initial.thresholdUsd?.let(::formatUsdInput) ?: "") }
    var amount by remember(initial) { mutableStateOf(initial.topUpAmountUsd?.let(::formatUsdInput) ?: "") }
    var error by remember { mutableStateOf<String?>(null) }

    HermesConfirmDialog(
        title = stringResource(R.string.parity_account_auto_reload),
        confirmLabel = if (submitting) "保存中…" else "保存",
        confirmEnabled = !submitting && !confirmBlocked,
        onConfirm = {
            if (!enabled) {
                onSave(false, initial.thresholdUsd ?: 0.0, initial.topUpAmountUsd ?: 0.0)
                return@HermesConfirmDialog
            }
            val th = threshold.trim().toDoubleOrNull()
            val amt = amount.trim().toDoubleOrNull()
            if (th == null || !th.isFinite() || th < 0.0 || amt == null || !amt.isFinite() || amt <= 0.0) {
                error = "请填写有效的触发阈值与补至余额目标"
                return@HermesConfirmDialog
            }
            if (amt <= th) {
                error = "补至余额目标须高于触发阈值"
                return@HermesConfirmDialog
            }
            onSave(true, th, amt)
        },
        onDismiss = { if (!submitting) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !submitting, dismissOnClickOutside = !submitting),
        body = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("开启自动充值", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        enabled = !submitting,
                        colors = hermesSwitchColors(LocalPalette.current),
                    )
                }
                if (enabled) {
                    OutlinedTextField(
                        value = threshold,
                        onValueChange = {
                            threshold = it
                            error = null
                        },
                        enabled = !submitting,
                        label = { Text("触发阈值 (USD)") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = amount,
                        onValueChange = {
                            amount = it
                            error = null
                        },
                        enabled = !submitting,
                        label = { Text("补至余额目标 (USD)") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
    )
}
