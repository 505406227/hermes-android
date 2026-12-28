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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import java.util.Locale

@Immutable
internal data class AccountPlanUiState(
    val overview: AccountPlanOverview = AccountPlanOverview(),
    val accountDisplayName: String? = null,
    val accountEmail: String? = null,
    val serverLabel: String? = null,
    val loading: Boolean = false,
    val initialized: Boolean = false,
    val busyAction: String? = null,
    val activeChargeStatus: BillingChargeStatusResult? = null,
    val activeStepUp: BillingStepUpResult? = null,
    val lastError: BillingEnvelopeError? = null,
    val notice: String? = null,
)

internal interface AccountPlanActions {
    suspend fun refresh(): Result<Unit>

    suspend fun openPortalInBrowser(url: HttpUrl): Result<Unit>

    suspend fun signInNous(): Result<Unit>

    suspend fun signOutCurrentServer(): Result<Unit>

    suspend fun reconnectServer(): Result<Unit>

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

    suspend fun requestStepUp(): Result<BillingStepUpResult>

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

    data object ReconnectServer : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.READ
        override val targetKey = "reconnect"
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
    ) : AccountPlanOperation {
        override val kind = AccountPlanOperationKind.WRITE
        override val targetKey = String.format(Locale.ROOT, "charge:%.2f", amountUsd)
    }

    data class UpgradeTier(
        val tierId: String,
        val idempotencyKey: String,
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
) {
    val isSafeIdempotentWriteRetry: Boolean
        get() = retryAction is BoundRetryAction.SafeRetryIdempotentWrite

    val requiresVerification: Boolean
        get() = retryAction is BoundRetryAction.VerifyReconcile || error.policy.ambiguousMidPoll
}

internal fun retryButtonLabel(boundError: BoundBillingError): String? =
    when (boundError.retryAction) {
        is BoundRetryAction.SafeRetryIdempotentWrite -> "安全重试"
        is BoundRetryAction.VerifyReconcile -> "刷新确认状态"
        is BoundRetryAction.RetryRead -> "重试"
        BoundRetryAction.None -> null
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
) {
    var previewDialog by mutableStateOf<SubscriptionPreviewResult?>(null)
        private set
    var showTopUpDialog by mutableStateOf(false)
        private set
    var showAutoReloadDialog by mutableStateOf(false)
        private set
    var showSignOutServerDialog by mutableStateOf(false)
        private set
    var dialogSubmitting by mutableStateOf(false)
        private set
    var localStepUp by mutableStateOf<BillingStepUpResult?>(null)
        private set
    var localBoundError by mutableStateOf<BoundBillingError?>(null)
        private set

    private var operationSeq = 0L
    private var latestBannerOpId = 0L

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
        if (!dialogSubmitting) previewDialog = null
    }

    fun clearStepUp() {
        localStepUp = null
    }

    fun effectiveBoundError(state: AccountPlanUiState): BoundBillingError? {
        localBoundError?.let { return it }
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
        if (clearPriorError) localBoundError = null
        return opId
    }

    private fun setErrorIfLatest(
        opId: Long,
        operation: AccountPlanOperation,
        error: BillingEnvelopeError,
        retryAction: BoundRetryAction,
    ) {
        if (opId == latestBannerOpId) {
            localBoundError = BoundBillingError(opId, operation, error, retryAction)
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
    ) {
        val priorVerify = localBoundError?.takeIf { it.retryAction is BoundRetryAction.VerifyReconcile }
        val opId = beginOperation(clearPriorError = clearPriorError)
        val op = AccountPlanOperation.Refresh
        actions
            .refresh()
            .onSuccess {
                idempotency.markReconciled()
            }.onFailure { err ->
                if (err is CancellationException) throw err
                if (!clearPriorError && localBoundError != null) return@onFailure
                val env = readFailureEnvelope(err, fallbackMessage)
                if (priorVerify != null && idempotency.hasPendingVerification) {
                    setErrorIfLatest(opId, priorVerify.operation, env, priorVerify.retryAction)
                } else {
                    setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
                }
            }
    }

    suspend fun openPortal(rawUrl: String?) {
        val target = safeBillingPortalUrl(rawUrl) ?: safeBillingPortalUrl(DEFAULT_NOUS_PORTAL_BASE_URL) ?: return
        val opId = beginOperation()
        val op = AccountPlanOperation.OpenPortal(rawUrl)
        actions
            .openPortalInBrowser(target)
            .onFailure { err ->
                if (err is CancellationException) throw err
                val env = readFailureEnvelope(err, "无法打开 Nous Portal 页面")
                setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
            }
        val preserveError = localBoundError != null
        refresh(fallbackMessage = "返回后刷新账单状态失败", clearPriorError = !preserveError)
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

    suspend fun reconnectServer() {
        val opId = beginOperation()
        val op = AccountPlanOperation.ReconnectServer
        actions.reconnectServer().onFailure { err ->
            if (err is CancellationException) throw err
            val env = readFailureEnvelope(err, "重新连接服务器失败")
            setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
        }
    }

    suspend fun requestStepUp() {
        val opId = beginOperation()
        val op = AccountPlanOperation.RequestStepUp
        actions
            .requestStepUp()
            .onSuccess { step ->
                if (step.error != null) {
                    setErrorIfLatest(opId, op, step.error, readRetryAction(op, step.error))
                } else {
                    localStepUp = step
                    if (!step.verificationUrl.isNullOrBlank()) {
                        openPortal(step.verificationUrl)
                    }
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val env = readFailureEnvelope(err, "无法发起账单权限验证")
                setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
            }
    }

    suspend fun pollCharge(chargeId: String) {
        val opId = beginOperation()
        val op = AccountPlanOperation.PollCharge(chargeId)
        actions
            .pollCharge(chargeId)
            .onSuccess { res ->
                if (res.error != null) {
                    setErrorIfLatest(opId, op, res.error, readRetryAction(op, res.error))
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val env = readFailureEnvelope(err, "查询充值结算状态失败")
                setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
            }
    }

    suspend fun previewTier(tierId: String) {
        val opId = beginOperation()
        val op = AccountPlanOperation.PreviewTier(tierId)
        actions
            .previewTierChange(tierId)
            .onSuccess { res ->
                if (res.error != null) {
                    setErrorIfLatest(opId, op, res.error, readRetryAction(op, res.error))
                } else if (opId == latestBannerOpId) {
                    previewDialog = res
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val env = readFailureEnvelope(err, "获取套餐变更报价失败")
                setErrorIfLatest(opId, op, env, BoundRetryAction.RetryRead(op))
            }
    }

    suspend fun executeUpgrade(
        tierId: String,
        pinnedKey: String? = null,
    ) {
        if (dialogSubmitting) return
        val opId = beginOperation()
        val key = pinnedKey ?: idempotency.keyFor("upgrade", tierId)
        val op = AccountPlanOperation.UpgradeTier(tierId, key)
        dialogSubmitting = true
        try {
            actions
                .confirmTierUpgrade(tierId, key)
                .onSuccess { res ->
                    dialogSubmitting = false
                    previewDialog = null
                    if (res.error != null) {
                        val echoedKey = res.idempotencyKey?.takeIf(String::isNotBlank) ?: key
                        val opWithKey = AccountPlanOperation.UpgradeTier(tierId, echoedKey)
                        val isAmbiguous =
                            res.error.policy.ambiguousMidPoll ||
                                res.error.code.equals("internal_error", ignoreCase = true)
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
                                )
                                setErrorIfLatest(
                                    opId,
                                    opWithKey,
                                    res.error,
                                    BoundRetryAction.SafeRetryIdempotentWrite(opWithKey),
                                )
                            }
                            isAmbiguous -> {
                                idempotency.recordOutcome(
                                    action = "upgrade",
                                    target = tierId,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = true,
                                    echoedKey = echoedKey,
                                )
                                setErrorIfLatest(
                                    opId,
                                    opWithKey,
                                    res.error,
                                    BoundRetryAction.VerifyReconcile(opWithKey, AccountPlanOperation.Refresh),
                                )
                            }
                            else -> {
                                idempotency.recordOutcome(
                                    action = "upgrade",
                                    target = tierId,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = false,
                                )
                                setErrorIfLatest(opId, opWithKey, res.error, BoundRetryAction.None)
                            }
                        }
                    } else {
                        idempotency.recordOutcome("upgrade", tierId, true, null)
                        if (!res.recoveryUrl.isNullOrBlank()) {
                            openPortal(res.recoveryUrl)
                        } else {
                            refresh(fallbackMessage = "升级后刷新套餐状态失败")
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    dialogSubmitting = false
                    previewDialog = null
                    val env = ambiguousFailureEnvelope(err, "升级请求结果未确认，请先刷新核对套餐状态")
                    idempotency.recordOutcome("upgrade", tierId, false, env, ambiguous = true)
                    setErrorIfLatest(
                        opId,
                        op,
                        env,
                        BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                    )
                }
        } finally {
            dialogSubmitting = false
        }
    }

    suspend fun executeTopUp(
        amountUsd: Double,
        pinnedKey: String? = null,
    ) {
        if (dialogSubmitting) return
        val opId = beginOperation()
        val target = String.format(Locale.ROOT, "%.2f", amountUsd)
        val key = pinnedKey ?: idempotency.keyFor("charge", target)
        val op = AccountPlanOperation.TopUp(amountUsd, key)
        dialogSubmitting = true
        try {
            actions
                .startTopUp(amountUsd, key)
                .onSuccess { res ->
                    dialogSubmitting = false
                    showTopUpDialog = false
                    if (res.error != null) {
                        val echoedKey = res.idempotencyKey?.takeIf(String::isNotBlank) ?: key
                        val opWithKey = AccountPlanOperation.TopUp(amountUsd, echoedKey)
                        val isAmbiguous =
                            res.error.policy.ambiguousMidPoll ||
                                res.error.code.equals("internal_error", ignoreCase = true)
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
                                )
                                setErrorIfLatest(
                                    opId,
                                    opWithKey,
                                    res.error,
                                    BoundRetryAction.SafeRetryIdempotentWrite(opWithKey),
                                )
                            }
                            isAmbiguous -> {
                                idempotency.recordOutcome(
                                    action = "charge",
                                    target = target,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = true,
                                    echoedKey = echoedKey,
                                )
                                setErrorIfLatest(
                                    opId,
                                    opWithKey,
                                    res.error,
                                    BoundRetryAction.VerifyReconcile(opWithKey, AccountPlanOperation.Refresh),
                                )
                            }
                            else -> {
                                idempotency.recordOutcome(
                                    action = "charge",
                                    target = target,
                                    succeeded = false,
                                    error = res.error,
                                    ambiguous = false,
                                )
                                setErrorIfLatest(opId, opWithKey, res.error, BoundRetryAction.None)
                            }
                        }
                    } else {
                        idempotency.recordOutcome("charge", target, true, null)
                        res.chargeId?.let { id -> pollCharge(id) }
                        val preserveError = localBoundError != null
                        refresh(fallbackMessage = "刷新余额失败", clearPriorError = !preserveError)
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    dialogSubmitting = false
                    showTopUpDialog = false
                    val env = ambiguousFailureEnvelope(err, "充值请求结果未确认，请先刷新核对状态，避免重复扣款")
                    idempotency.recordOutcome("charge", target, false, env, ambiguous = true)
                    setErrorIfLatest(
                        opId,
                        op,
                        env,
                        BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh),
                    )
                }
        } finally {
            dialogSubmitting = false
        }
    }

    suspend fun scheduleTierChange(
        tierId: String?,
        cancel: Boolean,
    ) {
        if (dialogSubmitting) return
        val opId = beginOperation()
        val op = AccountPlanOperation.ScheduleTierChange(tierId, cancel)
        dialogSubmitting = true
        try {
            actions
                .scheduleTierChange(tierId, cancel)
                .onSuccess { res ->
                    dialogSubmitting = false
                    previewDialog = null
                    if (res.error != null) {
                        setErrorIfLatest(opId, op, res.error, nonIdempotentWriteEnvelopeErrorRetry(op, res.error))
                    } else {
                        refresh(fallbackMessage = "刷新订阅状态失败")
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    dialogSubmitting = false
                    previewDialog = null
                    val env = ambiguousFailureEnvelope(err, "预约套餐变更结果未确认，请先刷新核对状态")
                    setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh))
                }
        } finally {
            dialogSubmitting = false
        }
    }

    suspend fun resumeSubscription() {
        val opId = beginOperation()
        val op = AccountPlanOperation.ResumeSubscription
        actions
            .resumeSubscription()
            .onSuccess { res ->
                if (res.error != null) {
                    setErrorIfLatest(opId, op, res.error, nonIdempotentWriteEnvelopeErrorRetry(op, res.error))
                } else {
                    refresh(fallbackMessage = "刷新订阅状态失败")
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val env = ambiguousFailureEnvelope(err, "撤销预约变更结果未确认，请先刷新核对状态")
                setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh))
            }
    }

    suspend fun updateAutoReload(
        enabled: Boolean,
        thresholdUsd: Double?,
        topUpAmountUsd: Double?,
    ) {
        if (dialogSubmitting) return
        val opId = beginOperation()
        val op = AccountPlanOperation.UpdateAutoReload(enabled, thresholdUsd, topUpAmountUsd)
        dialogSubmitting = true
        try {
            actions
                .updateAutoReload(enabled, thresholdUsd, topUpAmountUsd)
                .onSuccess { res ->
                    dialogSubmitting = false
                    showAutoReloadDialog = false
                    if (res.error != null) {
                        setErrorIfLatest(opId, op, res.error, nonIdempotentWriteEnvelopeErrorRetry(op, res.error))
                    } else {
                        refresh(fallbackMessage = "刷新自动充值设置失败")
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    dialogSubmitting = false
                    showAutoReloadDialog = false
                    val env = ambiguousFailureEnvelope(err, "保存自动充值设置结果未确认，请先刷新核对状态")
                    setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh))
                }
        } finally {
            dialogSubmitting = false
        }
    }

    suspend fun updateKeepGoing(enabled: Boolean) {
        val opId = beginOperation()
        val op = AccountPlanOperation.UpdateKeepGoing(enabled)
        actions
            .updateKeepGoingOnCredits(enabled)
            .onSuccess { res ->
                if (res.error != null) {
                    setErrorIfLatest(opId, op, res.error, nonIdempotentWriteEnvelopeErrorRetry(op, res.error))
                } else {
                    refresh(fallbackMessage = "刷新额度设置失败")
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val env = ambiguousFailureEnvelope(err, "更新余额继续使用设置结果未确认，请先刷新核对状态")
                setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh))
            }
    }

    suspend fun provisionFreeTier() {
        val opId = beginOperation()
        val op = AccountPlanOperation.ProvisionFreeTier
        actions
            .provisionOrClaimFreeTier()
            .onSuccess { res ->
                if (res.error != null) {
                    setErrorIfLatest(opId, op, res.error, nonIdempotentWriteEnvelopeErrorRetry(op, res.error))
                } else {
                    refresh(fallbackMessage = "刷新体验额度状态失败")
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val env = ambiguousFailureEnvelope(err, "更新体验额度结果未确认，请先刷新核对状态")
                setErrorIfLatest(opId, op, env, BoundRetryAction.VerifyReconcile(op, AccountPlanOperation.Refresh))
            }
    }

    suspend fun retry(boundError: BoundBillingError) {
        if (boundError.operationId != 0L && boundError.operationId != localBoundError?.operationId) return
        when (val action = boundError.retryAction) {
            BoundRetryAction.None -> Unit
            is BoundRetryAction.RetryRead -> dispatchRead(action.operation)
            is BoundRetryAction.SafeRetryIdempotentWrite ->
                when (val op = action.operation) {
                    is AccountPlanOperation.TopUp -> executeTopUp(op.amountUsd, pinnedKey = op.idempotencyKey)
                    is AccountPlanOperation.UpgradeTier -> executeUpgrade(op.tierId, pinnedKey = op.idempotencyKey)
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
            AccountPlanOperation.ReconnectServer -> reconnectServer()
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
    val controller = remember(actions) { AccountPlanOperationController(actions) }

    BackHandler(enabled = LocalPaneBackEnabled.current, onBack = onBack)
    val effectiveBoundError = controller.effectiveBoundError(state)
    val effectiveStepUp = controller.localStepUp ?: state.activeStepUp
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
            title = "账号与套餐",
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

                val pendingStepUp =
                    effectiveStepUp?.takeIf {
                        !it.granted && (!it.userCode.isNullOrBlank() || !it.verificationUrl.isNullOrBlank())
                    }
                pendingStepUp?.let { step ->
                    BillingStepUpCard(
                        stepUp = step,
                        onOpenVerification = {
                            scope.launch { controller.openPortal(step.verificationUrl ?: step.portalUrl) }
                        },
                        onRefreshAfterVerify = {
                            controller.clearStepUp()
                            scope.launch { controller.refresh(fallbackMessage = "刷新验证状态失败") }
                        },
                    )
                }

                effectiveBoundError?.let { boundError ->
                    BillingRefusalRecoveryCard(
                        boundError = boundError,
                        onLogin = { scope.launch { controller.signInNous() } },
                        onOpenPortal = {
                            scope.launch { controller.openPortal(boundError.error.portalUrl ?: state.overview.portal.portalUrl) }
                        },
                        onReconnect = { scope.launch { controller.reconnectServer() } },
                        onRetry = { scope.launch { controller.retry(boundError) } },
                        onStepUp = { scope.launch { controller.requestStepUp() } },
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
                            onSignIn = { scope.launch { controller.signInNous() } },
                            onSignOutCurrentServer = { controller.openSignOutDialog() },
                            onOpenPortal = { scope.launch { controller.openPortal(state.overview.portal.portalUrl) } },
                        )

                        state.overview.freeTier?.takeIf { it.active || it.welcomeTrial }?.let { freeTier ->
                            FreeTierStatusCard(
                                freeTier = freeTier,
                                onUpgradeOrClaim = {
                                    if (!freeTier.portalUrl.isNullOrBlank()) {
                                        scope.launch { controller.openPortal(freeTier.portalUrl) }
                                    } else {
                                        scope.launch { controller.provisionFreeTier() }
                                    }
                                },
                            )
                        }

                        UsageBarsAndWindowsCard(
                            usage = state.overview.usage,
                            keepGoingOnCredits = state.overview.billing?.keepGoingOnCredits,
                            busy = state.busyAction != null,
                            onToggleKeepGoing = { enabled ->
                                scope.launch { controller.updateKeepGoing(enabled) }
                            },
                        )

                        BillingControlsCard(
                            billing = state.overview.billing,
                            activeCharge = state.activeChargeStatus,
                            onTopUp = { controller.openTopUpDialog() },
                            onEditAutoReload = { controller.openAutoReloadDialog() },
                            onOpenPortal = {
                                scope.launch {
                                    controller.openPortal(state.overview.billing?.portalUrl ?: state.overview.portal.portalUrl)
                                }
                            },
                            onPollCharge = { chargeId ->
                                scope.launch { controller.pollCharge(chargeId) }
                            },
                        )

                        SubscriptionPlansCard(
                            subscription = state.overview.subscription,
                            busy = state.busyAction != null,
                            onPreviewTier = { tierId ->
                                scope.launch { controller.previewTier(tierId) }
                            },
                            onResumeSubscription = {
                                scope.launch { controller.resumeSubscription() }
                            },
                            onManageInPortal = {
                                scope.launch {
                                    controller.openPortal(state.overview.subscription?.portalUrl ?: state.overview.portal.portalUrl)
                                }
                            },
                        )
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
            submitting = controller.dialogSubmitting,
            onDismiss = { controller.dismissPreviewDialog() },
            onConfirmUpgrade = { targetId -> scope.launch { controller.executeUpgrade(targetId) } },
            onScheduleDowngrade = { targetId -> scope.launch { controller.scheduleTierChange(targetId, cancel = false) } },
        )
    }

    if (controller.showTopUpDialog) {
        OneTimeTopUpDialog(
            submitting = controller.dialogSubmitting,
            onDismiss = { controller.dismissTopUpDialog() },
            onConfirm = { amount -> scope.launch { controller.executeTopUp(amount) } },
        )
    }

    if (controller.showAutoReloadDialog) {
        AutoReloadConfigDialog(
            initial = state.overview.billing?.autoReload ?: BillingAutoReloadConfig(),
            submitting = controller.dialogSubmitting,
            onDismiss = { controller.dismissAutoReloadDialog() },
            onSave = { enabled, threshold, amount ->
                scope.launch { controller.updateAutoReload(enabled, threshold, amount) }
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
    onSignIn: () -> Unit,
    onSignOutCurrentServer: () -> Unit,
    onOpenPortal: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val portal = overview.portal
    val statusBadge =
        when {
            portal.freeTier -> "Free 试用" to HermesBadgeTone.Tertiary
            portal.loggedIn -> (overview.usage.planName ?: "已登录 Nous") to HermesBadgeTone.Primary
            else -> "未登录" to HermesBadgeTone.Neutral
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
                    text = displayName?.takeIf(String::isNotBlank) ?: if (portal.freeTier) "Nous 免费体验账号" else "Nous 账号",
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.onSurface,
                )
                email?.takeIf(String::isNotBlank)?.let { addr ->
                    Text(addr, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                overview.usage.renewsDisplay?.let { renew ->
                    Text("续费 / 重置: $renew", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
            HermesTonalBadge(text = statusBadge.first, tone = statusBadge.second, tabular = false)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!portal.loggedIn || portal.freeTier) {
                HermesButton(
                    text = if (portal.freeTier) "登录正式账号" else "登录 Nous",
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

@Composable
private fun UsageBarsAndWindowsCard(
    usage: BillingUsageModel,
    keepGoingOnCredits: Boolean?,
    busy: Boolean,
    onToggleKeepGoing: (Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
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

        if (!usage.available && usage.usageWindows.isEmpty()) {
            Text(
                text = "当前暂无可用额度读数（服务端未返回账单视图，可点击「管理 Portal」查看）。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            return
        }

        usage.planBar?.let { bar ->
            DollarUsageBarRow(title = "订阅套餐额度", bar = bar)
        }
        usage.topupBar?.let { bar ->
            DollarUsageBarRow(title = "一次性充值余额", bar = bar)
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

        if (keepGoingOnCredits != null) {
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
    onTopUp: () -> Unit,
    onEditAutoReload: () -> Unit,
    onOpenPortal: () -> Unit,
    onPollCharge: (String) -> Unit,
) {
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
        Text("充值、自动续充与月度上限", style = MaterialTheme.typography.titleSmall, color = scheme.onSurface)

        billing?.monthlySpend?.let { spend ->
            val spentText = spend.currentMonthSpendUsd?.let { String.format(Locale.ROOT, "$%.2f", it) } ?: "暂无"
            val capText = spend.monthlyCapUsd?.let { String.format(Locale.ROOT, "$%.2f", it) } ?: "未设上限"
            Text("当月消费: $spentText · 月度支出上限: $capText", style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
            spend.capProgressFraction?.let { frac ->
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp)),
                    trackColor = scheme.surfaceContainerHighest,
                )
            }
        }

        billing?.paymentMethod?.let { pm ->
            val label =
                if (pm.hasPaymentMethod && pm.last4 != null) {
                    "支付方式: ${pm.brand ?: "银行卡"} •••• ${pm.last4}"
                } else {
                    "尚未绑定支付方式（需在 Nous Portal 添加）"
                }
            Text(label, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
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

        activeCharge?.let { charge ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(scheme.surfaceContainer)
                        .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "最近充值状态: ${localizeChargeStatus(charge.status)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurface,
                )
                if (charge.status == "pending") {
                    HermesButton(
                        text = "查询状态",
                        onClick = { onPollCharge(charge.chargeId) },
                        style = HermesButtonStyle.Text,
                    )
                }
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            HermesButton(
                text = "一次性充值",
                onClick = onTopUp,
                style = HermesButtonStyle.Primary,
            )
            HermesButton(
                text = "自动充值设置",
                onClick = onEditAutoReload,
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
    busy: Boolean,
    onPreviewTier: (String) -> Unit,
    onResumeSubscription: () -> Unit,
    onManageInPortal: () -> Unit,
) {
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
                        text = "已预约变更: ${pending.targetTierName ?: pending.kind}",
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
                    text = "撤销变更",
                    onClick = onResumeSubscription,
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BillingStepUpCard(
    stepUp: BillingStepUpResult,
    onOpenVerification: () -> Unit,
    onRefreshAfterVerify: () -> Unit,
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
        stepUp.userCode?.let { code ->
            Text(
                text = "验证码: $code",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = scheme.onPrimaryContainer,
            )
        }
        stepUp.expiresInSeconds?.let { sec ->
            Text(
                text = "请在 ${sec / 60} 分钟内于浏览器中确认授权",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onPrimaryContainer,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!stepUp.verificationUrl.isNullOrBlank() || !stepUp.portalUrl.isNullOrBlank()) {
                HermesButton(
                    text = "打开验证页面",
                    onClick = onOpenVerification,
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Browser,
                )
            }
            HermesButton(
                text = "已完成，刷新状态",
                onClick = onRefreshAfterVerify,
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
        }
        when (error.policy.recovery) {
            BillingRecovery.LOGIN ->
                HermesButton(text = "重新登录 Nous", onClick = onLogin, style = HermesButtonStyle.Primary)
            BillingRecovery.PORTAL ->
                HermesButton(
                    text = "前往 Nous Portal 处理",
                    onClick = onOpenPortal,
                    style = HermesButtonStyle.Primary,
                    leadingIcon = AppIconName.Browser,
                )
            BillingRecovery.RECONNECT ->
                HermesButton(text = "重新连接服务器", onClick = onReconnect, style = HermesButtonStyle.Primary)
            BillingRecovery.RETRY ->
                retryButtonLabel(boundError)?.let { label ->
                    HermesButton(
                        text = label,
                        onClick = onRetry,
                        style = HermesButtonStyle.Tonal,
                    )
                }
            BillingRecovery.STEP_UP ->
                HermesButton(
                    text = "完成账单权限验证",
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

@Composable
private fun SubscriptionPreviewDialog(
    preview: SubscriptionPreviewResult,
    submitting: Boolean,
    onDismiss: () -> Unit,
    onConfirmUpgrade: (String) -> Unit,
    onScheduleDowngrade: (String) -> Unit,
) {
    val targetId = preview.targetTierId
    val classified = classifySubscriptionPreviewEffect(preview.effect)
    HermesConfirmDialog(
        title = "确认套餐变更",
        confirmLabel = if (submitting) "提交中…" else classified.confirmLabel,
        confirmEnabled = !submitting && targetId != null && classified.actionable,
        onConfirm = {
            if (targetId != null && classified.actionable) {
                if (classified.isChargeNow) onConfirmUpgrade(targetId) else onScheduleDowngrade(targetId)
            }
        },
        onDismiss = { if (!submitting) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !submitting, dismissOnClickOutside = !submitting),
        body = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("目标方案: ${preview.targetTierName ?: targetId.orEmpty()}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = classified.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                preview.monthlyCreditsDelta?.let {
                    Text("月度额度变化: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                preview.amountDueNowCents?.let { cents ->
                    val usd = cents / 100.0
                    Text(
                        text = "本次应付差额: ${String.format(Locale.ROOT, "$%.2f", usd)}",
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
    submitting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Double) -> Unit,
) {
    val presets = listOf(10.0, 25.0, 50.0, 100.0)
    var selectedText by remember { mutableStateOf("25") }
    var error by remember { mutableStateOf<String?>(null) }

    HermesConfirmDialog(
        title = "一次性购买充值额度",
        confirmLabel = if (submitting) "提交中…" else "确认充值",
        confirmEnabled = !submitting,
        onConfirm = {
            val value = selectedText.trim().toDoubleOrNull()
            if (value == null || !value.isFinite() || value <= 0.0 || value > 10_000.0) {
                error = "请输入有效的美元充值金额"
                return@HermesConfirmDialog
            }
            onConfirm(value)
        },
        onDismiss = { if (!submitting) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !submitting, dismissOnClickOutside = !submitting),
        body = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    presets.forEach { preset ->
                        val label = "$${preset.toInt()}"
                        HermesFilterChip(
                            label = label,
                            selected = selectedText.toDoubleOrNull() == preset,
                            enabled = !submitting,
                            onClick = {
                                selectedText = preset.toInt().toString()
                                error = null
                            },
                        )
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
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
    )
}

@Composable
private fun AutoReloadConfigDialog(
    initial: BillingAutoReloadConfig,
    submitting: Boolean,
    onDismiss: () -> Unit,
    onSave: (enabled: Boolean, thresholdUsd: Double?, topUpAmountUsd: Double?) -> Unit,
) {
    var enabled by remember(initial) { mutableStateOf(initial.enabled) }
    var threshold by remember(initial) { mutableStateOf(initial.thresholdUsd?.let(::formatUsdInput) ?: "") }
    var amount by remember(initial) { mutableStateOf(initial.topUpAmountUsd?.let(::formatUsdInput) ?: "") }
    var error by remember { mutableStateOf<String?>(null) }

    HermesConfirmDialog(
        title = "自动充值设置",
        confirmLabel = if (submitting) "保存中…" else "保存",
        confirmEnabled = !submitting,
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
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
