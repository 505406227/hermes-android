package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val DEFAULT_NOUS_PORTAL_BASE_URL = "https://portal.nousresearch.com"

/**
 * Mirrors upstream `apps/shared/src/billing-policy.ts::BillingRecovery`.
 */
internal enum class BillingRecovery {
    LOGIN,
    NONE,
    PORTAL,
    RECONNECT,
    RETRY,
    STEP_UP,
}

@Immutable
internal data class BillingRefusalPolicy(
    val recovery: BillingRecovery,
    val ambiguousMidPoll: Boolean = false,
    val reuseIdempotencyKey: Boolean = false,
)

/**
 * Exact 24-code closed refusal set from upstream `apps/shared/src/billing-types.ts`
 * and `apps/shared/src/billing-policy.ts`.
 */
internal enum class KnownBillingRefusalCode(
    val wireCode: String,
    val policy: BillingRefusalPolicy,
) {
    AUTO_TOP_UP_DISABLED_FAILURES("auto_top_up_disabled_failures", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    CLI_BILLING_DISABLED("cli_billing_disabled", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    CONSENT_REQUIRED("consent_required", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    ENDPOINT_UNAVAILABLE(
        "endpoint_unavailable",
        BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
    ),
    IDEMPOTENCY_CONFLICT("idempotency_conflict", BillingRefusalPolicy(BillingRecovery.NONE)),
    IDEMPOTENCY_KEY_REQUIRED("idempotency_key_required", BillingRefusalPolicy(BillingRecovery.NONE)),
    INSUFFICIENT_SCOPE(
        "insufficient_scope",
        BillingRefusalPolicy(BillingRecovery.STEP_UP, ambiguousMidPoll = true),
    ),
    INTERNAL_ERROR("internal_error", BillingRefusalPolicy(BillingRecovery.RETRY)),
    INVALID_CHARGE_ID("invalid_charge_id", BillingRefusalPolicy(BillingRecovery.NONE)),
    INVALID_REQUEST("invalid_request", BillingRefusalPolicy(BillingRecovery.NONE)),
    MONTHLY_CAP_EXCEEDED("monthly_cap_exceeded", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    NETWORK_ERROR(
        "network_error",
        BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
    ),
    NO_PAYMENT_METHOD("no_payment_method", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    ORG_ACCESS_DENIED("org_access_denied", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    PREVIEW_REJECTED("preview_rejected", BillingRefusalPolicy(BillingRecovery.NONE)),
    RATE_LIMITED(
        "rate_limited",
        BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
    ),
    REMOTE_SPENDING_DISABLED("remote_spending_disabled", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    REMOTE_SPENDING_REVOKED(
        "remote_spending_revoked",
        BillingRefusalPolicy(BillingRecovery.RECONNECT, ambiguousMidPoll = true),
    ),
    ROLE_REQUIRED("role_required", BillingRefusalPolicy(BillingRecovery.PORTAL)),
    SESSION_REVOKED(
        "session_revoked",
        BillingRefusalPolicy(BillingRecovery.LOGIN, ambiguousMidPoll = true),
    ),
    STRIPE_UNAVAILABLE(
        "stripe_unavailable",
        BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
    ),
    TEMPORARILY_UNAVAILABLE(
        "temporarily_unavailable",
        BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
    ),
    UPGRADE_CAP_EXCEEDED("upgrade_cap_exceeded", BillingRefusalPolicy(BillingRecovery.NONE)),
    VALIDATION_FAILED("validation_failed", BillingRefusalPolicy(BillingRecovery.NONE)),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireCode }

        fun fromWire(code: String?): KnownBillingRefusalCode? = code?.trim()?.lowercase()?.let(byWire::get)
    }
}

internal fun resolveBillingRefusalPolicy(code: String?): BillingRefusalPolicy =
    KnownBillingRefusalCode.fromWire(code)?.policy ?: BillingRefusalPolicy(BillingRecovery.NONE)

/**
 * Resolves a Portal / SCA URL safely for Custom Tabs:
 * accepts absolute `https://` URLs without embedded credentials or root-relative `/...` paths
 * resolved against [portalBaseUrl]. Rejects non-HTTPS schemes (`http:`, `javascript:`, etc.).
 */
internal fun safeBillingPortalUrl(
    raw: String?,
    portalBaseUrl: String = DEFAULT_NOUS_PORTAL_BASE_URL,
): HttpUrl? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) } ?: return null
    val resolved =
        if (trimmed.startsWith("/")) {
            portalBaseUrl.toHttpUrlOrNull()?.resolve(trimmed)
        } else {
            trimmed.toHttpUrlOrNull()
        } ?: return null
    return resolved.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
}

@Immutable
internal data class PortalFeatureStatus(
    val label: String,
    val state: String,
    val managedByNous: Boolean,
)

@Immutable
internal data class PortalAccountStatus(
    val supported: Boolean = true,
    val loggedIn: Boolean = false,
    val freeTier: Boolean = false,
    val portalUrl: String? = null,
    val inferenceUrl: String? = null,
    val provider: String = "",
    val features: List<PortalFeatureStatus> = emptyList(),
)

internal enum class UsageBarKind {
    PLAN,
    TOPUP,
}

@Immutable
internal data class UsageBarModel(
    val kind: UsageBarKind,
    val remainingDisplay: String,
    val totalDisplay: String,
    val spentDisplay: String,
    val pctUsed: Int?,
    val fillFraction: Float,
)

@Immutable
internal data class UsageWindowGauge(
    val label: String,
    val usedPercent: Double,
    val resetsAt: String? = null,
    val remainingDisplay: String? = null,
    val totalDisplay: String? = null,
)

@Immutable
internal data class BillingUsageModel(
    val available: Boolean = false,
    val status: String? = null,
    val planName: String? = null,
    val renewsAt: String? = null,
    val renewsDisplay: String? = null,
    val subscriptionRemainingDisplay: String? = null,
    val topupRemainingDisplay: String? = null,
    val totalSpendableDisplay: String? = null,
    val hasTopup: Boolean = false,
    val planBar: UsageBarModel? = null,
    val topupBar: UsageBarModel? = null,
    val usageWindowKind: String? = null,
    val usageWindows: List<UsageWindowGauge> = emptyList(),
)

@Immutable
internal data class BillingEnvelopeError(
    val code: String,
    val message: String,
    val portalUrl: String? = null,
    val retryAfterSeconds: Double? = null,
    val actor: String? = null,
    val policy: BillingRefusalPolicy = resolveBillingRefusalPolicy(code),
)

@Immutable
internal data class BillingPaymentMethodSummary(
    val hasPaymentMethod: Boolean,
    val brand: String? = null,
    val last4: String? = null,
    val expMonth: Int? = null,
    val expYear: Int? = null,
)

@Immutable
internal data class BillingAutoReloadConfig(
    val enabled: Boolean = false,
    val thresholdUsd: Double? = null,
    val topUpAmountUsd: Double? = null,
    val disabledReason: String? = null,
)

@Immutable
internal data class BillingMonthlySpendSummary(
    val currentMonthSpendUsd: Double? = null,
    val monthlyCapUsd: Double? = null,
    val defaultCapUsd: Double? = null,
) {
    val capProgressFraction: Float?
        get() {
            val spend = currentMonthSpendUsd ?: return null
            val cap = monthlyCapUsd?.takeIf { it > 0.0 } ?: return null
            return (spend / cap).toFloat().coerceIn(0f, 1f)
        }
}

@Immutable
internal data class BillingStateSnapshot(
    val ok: Boolean,
    val usage: BillingUsageModel = BillingUsageModel(),
    val paymentMethod: BillingPaymentMethodSummary? = null,
    val autoReload: BillingAutoReloadConfig? = null,
    val keepGoingOnCredits: Boolean? = null,
    val monthlySpend: BillingMonthlySpendSummary? = null,
    val remoteSpendingEnabled: Boolean = false,
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class SubscriptionTierOption(
    val id: String,
    val name: String,
    val priceDisplay: String,
    val monthlyCreditsDisplay: String? = null,
    val billingPeriod: String? = null,
    val features: List<String> = emptyList(),
    val isCurrent: Boolean = false,
    val isRecommended: Boolean = false,
)

@Immutable
internal data class PendingSubscriptionChange(
    val kind: String,
    val targetTierId: String? = null,
    val targetTierName: String? = null,
    val effectiveAt: String? = null,
)

@Immutable
internal data class SubscriptionStateSnapshot(
    val ok: Boolean,
    val currentTierId: String? = null,
    val currentTierName: String? = null,
    val status: String? = null,
    val renewsAt: String? = null,
    val tiers: List<SubscriptionTierOption> = emptyList(),
    val pendingChange: PendingSubscriptionChange? = null,
    val usage: BillingUsageModel = BillingUsageModel(),
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class SubscriptionPreviewResult(
    val ok: Boolean,
    val effect: String? = null,
    val reason: String? = null,
    val currentTierId: String? = null,
    val currentTierName: String? = null,
    val targetTierId: String? = null,
    val targetTierName: String? = null,
    val monthlyCreditsDelta: String? = null,
    val amountDueNowCents: Long? = null,
    val effectiveAt: String? = null,
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class BillingMutationResult(
    val ok: Boolean,
    val message: String? = null,
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class SubscriptionUpgradeResult(
    val ok: Boolean,
    val status: String? = null,
    val targetTierName: String? = null,
    val recoveryUrl: String? = null,
    val reason: String? = null,
    val idempotencyKey: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class BillingChargeResult(
    val ok: Boolean,
    val chargeId: String? = null,
    val idempotencyKey: String? = null,
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class BillingChargeStatusResult(
    val ok: Boolean,
    val chargeId: String,
    val status: String? = null,
    val amountUsd: Double? = null,
    val settledAt: String? = null,
    val reason: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class BillingStepUpResult(
    val ok: Boolean,
    val granted: Boolean = false,
    val verificationUrl: String? = null,
    val userCode: String? = null,
    val expiresInSeconds: Int? = null,
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
)

@Immutable
internal data class FreeTierStatusSnapshot(
    val supported: Boolean = true,
    val active: Boolean = false,
    val claimed: Boolean = false,
    val welcomeTrial: Boolean = false,
    val remainingDisplay: String? = null,
    val limitReached: Boolean = false,
    val nudgeText: String? = null,
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
)

/**
 * Unified read model keeping Nous Account/Subscription, Hosted Cloud Instances, and
 * third-party Model Provider Quotas strictly separated.
 */
@Immutable
internal data class AccountPlanOverview(
    val portal: PortalAccountStatus = PortalAccountStatus(supported = false),
    val usage: BillingUsageModel = BillingUsageModel(),
    val billing: BillingStateSnapshot? = null,
    val subscription: SubscriptionStateSnapshot? = null,
    val freeTier: FreeTierStatusSnapshot? = null,
    val hostedCloudMachineCount: Int = 0,
    val hostedCloudRunningCount: Int = 0,
    val providerQuotas: Map<String, ProviderQuota> = emptyMap(),
    val isSelfHostedServer: Boolean = false,
) {
    val isSelfHostedWithoutNous: Boolean
        get() = isSelfHostedServer && !portal.loggedIn && !portal.freeTier
}

/**
 * Tracks idempotency keys across transient retryable refusals (`reuseIdempotencyKey == true`),
 * rotating keys immediately when action parameters change or after terminal settlement/conflict.
 */
internal class BillingIdempotencyCoordinator(
    private val keyGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private var activeFingerprint: String? = null
    private var activeKey: String? = null
    private var ambiguousPendingVerification: Boolean = false

    val hasPendingVerification: Boolean
        get() = ambiguousPendingVerification && activeKey != null

    fun pendingVerificationKeyFor(
        action: String,
        target: String,
    ): String? = if (ambiguousPendingVerification && activeFingerprint == "$action:$target") activeKey else null

    fun markReconciled() {
        ambiguousPendingVerification = false
    }

    fun keyFor(
        action: String,
        target: String,
    ): String {
        val fingerprint = "$action:$target"
        val existing = activeKey
        if (activeFingerprint == fingerprint && existing != null) {
            return existing
        }
        val fresh = keyGenerator()
        activeFingerprint = fingerprint
        activeKey = fresh
        ambiguousPendingVerification = false
        return fresh
    }

    fun recordOutcome(
        action: String,
        target: String,
        succeeded: Boolean,
        error: BillingEnvelopeError?,
        ambiguous: Boolean = error?.policy?.ambiguousMidPoll == true,
        echoedKey: String? = null,
    ) {
        val fingerprint = "$action:$target"
        if (activeFingerprint != fingerprint) return
        if (succeeded) {
            clear()
            return
        }
        val preserved = echoedKey?.trim()?.takeIf { it.isNotEmpty() } ?: activeKey
        val keep = ambiguous || error?.policy?.reuseIdempotencyKey == true
        if (keep && preserved != null) {
            activeKey = preserved
            ambiguousPendingVerification = ambiguous
        } else {
            clear()
        }
    }

    fun clear() {
        activeFingerprint = null
        activeKey = null
        ambiguousPendingVerification = false
    }
}

internal fun interface GatewayRpcCaller {
    suspend fun call(
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit,
    ): JSONObject
}

private const val MAX_PORTAL_HTTP_BYTES: Long = 512L * 1024L

private val portalSkippedResponseKeys: Set<String> =
    setOf(
        "token",
        "access_token",
        "refresh_token",
        "api_key",
        "secret",
        "password",
        "cookie",
    )

/**
 * Full Section B Nous Account & Plan / Billing / Subscription / Free Tier client:
 * - HTTP: `GET /api/portal`
 * - Fail-open JSON-RPC (`tui_gateway/contracts/billing_delegation_pets.py` & `config_free_tier_control.py`):
 *   `usage.bars`, `billing.state`, `subscription.{state,preview,change,resume,upgrade}`,
 *   `billing.{charge,charge_status,auto_reload,keep_going_on_credits,step_up}`,
 *   `free_tier.{status,provision,challenge_result,ack_notice,claim_nudge}`
 */
internal class AccountBillingClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
    private val rpc: GatewayRpcCaller,
    private val profile: String? = null,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val portalEndpoint = requireNotNull(origin.resolve("/api/portal"))
    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    suspend fun fetchPortalStatus(beforeSend: () -> Unit = {}): PortalAccountStatus {
        val url =
            portalEndpoint
                .newBuilder()
                .apply {
                    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("profile", it) }
                }.build()
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .get()
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        beforeSend()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(Result.failure(ApiException("无法读取账号状态", retryable = true)))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (it.code in setOf(404, 405, 501)) {
                                        return@use PortalAccountStatus(supported = false)
                                    }
                                    if (!it.isSuccessful) {
                                        throw ApiException(
                                            httpMessage(it.code),
                                            httpCode = it.code,
                                            retryable = it.code == 429 || it.code in 500..599,
                                        )
                                    }
                                    val source = it.body.source()
                                    if (it.body.contentLength() > MAX_PORTAL_HTTP_BYTES ||
                                        source.request(MAX_PORTAL_HTTP_BYTES + 1)
                                    ) {
                                        throw ApiException("账号状态响应过大", 502)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    val parsed =
                                        StrictJsonReader(raw, skipKeys = portalSkippedResponseKeys).read() as? JSONObject
                                            ?: throw ApiException("账号状态格式无效", 502)
                                    parsePortalAccountStatus(parsed)
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("账号状态格式无效", 502)
                                    is IOException -> throw ApiException("读取账号状态失败", 503, retryable = true)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    suspend fun fetchUsageBars(beforeSend: () -> Unit = {}): BillingUsageModel =
        parseUsageModel(rpc.call("usage.bars", profileParams(), beforeSend))

    suspend fun fetchBillingState(beforeSend: () -> Unit = {}): BillingStateSnapshot =
        parseBillingState(rpc.call("billing.state", profileParams(), beforeSend))

    suspend fun fetchSubscriptionState(beforeSend: () -> Unit = {}): SubscriptionStateSnapshot =
        parseSubscriptionState(rpc.call("subscription.state", profileParams(), beforeSend))

    suspend fun previewSubscriptionChange(
        subscriptionTypeId: String,
        beforeSend: () -> Unit = {},
    ): SubscriptionPreviewResult {
        val trimmed = subscriptionTypeId.trim()
        require(trimmed.isNotEmpty() && trimmed.none(Char::isISOControl)) { "套餐标识无效" }
        val params = profileParams().put("subscription_type_id", trimmed)
        return parseSubscriptionPreview(rpc.call("subscription.preview", params, beforeSend))
    }

    suspend fun scheduleSubscriptionChange(
        subscriptionTypeId: String? = null,
        cancel: Boolean = false,
        beforeSend: () -> Unit = {},
    ): BillingMutationResult {
        require(cancel || !subscriptionTypeId.isNullOrBlank()) { "请指定目标套餐或取消订阅" }
        val params =
            profileParams().apply {
                subscriptionTypeId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("subscription_type_id", it) }
                put("cancel", cancel)
            }
        return parseBillingMutation(rpc.call("subscription.change", params, beforeSend))
    }

    suspend fun resumeSubscription(beforeSend: () -> Unit = {}): BillingMutationResult =
        parseBillingMutation(rpc.call("subscription.resume", profileParams(), beforeSend))

    suspend fun upgradeSubscription(
        subscriptionTypeId: String,
        idempotencyKey: String = UUID.randomUUID().toString(),
        beforeSend: () -> Unit = {},
    ): SubscriptionUpgradeResult {
        val trimmed = subscriptionTypeId.trim()
        require(trimmed.isNotEmpty() && trimmed.none(Char::isISOControl)) { "套餐标识无效" }
        require(idempotencyKey.isNotBlank() && idempotencyKey.length <= 128) { "幂等键无效" }
        val params =
            profileParams()
                .put("subscription_type_id", trimmed)
                .put("idempotency_key", idempotencyKey)
        return parseSubscriptionUpgrade(rpc.call("subscription.upgrade", params, beforeSend), idempotencyKey)
    }

    suspend fun startTopUpCharge(
        amountUsd: Double,
        idempotencyKey: String = UUID.randomUUID().toString(),
        beforeSend: () -> Unit = {},
    ): BillingChargeResult {
        require(amountUsd.isFinite() && amountUsd > 0.0 && amountUsd <= 10_000.0) { "充值金额必须在有效范围内" }
        require(idempotencyKey.isNotBlank() && idempotencyKey.length <= 128) { "幂等键无效" }
        val params =
            profileParams()
                .put("amount_usd", amountUsd)
                .put("idempotency_key", idempotencyKey)
        return parseBillingCharge(rpc.call("billing.charge", params, beforeSend), idempotencyKey)
    }

    suspend fun pollChargeStatus(
        chargeId: String,
        beforeSend: () -> Unit = {},
    ): BillingChargeStatusResult {
        val trimmed = chargeId.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 128 && trimmed.none(Char::isISOControl)) { "充值单号无效" }
        val params = JSONObject().put("charge_id", trimmed)
        return parseBillingChargeStatus(trimmed, rpc.call("billing.charge_status", params, beforeSend))
    }

    suspend fun updateAutoReload(
        enabled: Boolean,
        thresholdUsd: Double? = null,
        topUpAmountUsd: Double? = null,
        beforeSend: () -> Unit = {},
    ): BillingMutationResult {
        val resolvedThreshold: Double
        val resolvedTopUp: Double
        if (enabled) {
            require(thresholdUsd != null && thresholdUsd.isFinite() && thresholdUsd >= 0.0) { "请填写有效的自动充值阈值" }
            require(topUpAmountUsd != null && topUpAmountUsd.isFinite() && topUpAmountUsd > 0.0) { "请填写有效的自动充值金额" }
            require(topUpAmountUsd > thresholdUsd) { "补至余额目标须高于触发阈值" }
            resolvedThreshold = thresholdUsd
            resolvedTopUp = topUpAmountUsd
        } else {
            // Upstream billing.auto_reload requires both threshold and top_up_amount even when disabling.
            resolvedThreshold = thresholdUsd?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            resolvedTopUp = topUpAmountUsd?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        }
        val params =
            profileParams().apply {
                put("enabled", enabled)
                put("threshold", resolvedThreshold)
                put("top_up_amount", resolvedTopUp)
            }
        return parseBillingMutation(rpc.call("billing.auto_reload", params, beforeSend))
    }

    suspend fun updateKeepGoingOnCredits(
        enabled: Boolean,
        beforeSend: () -> Unit = {},
    ): BillingMutationResult {
        val params = profileParams().put("enabled", enabled)
        return parseBillingMutation(rpc.call("billing.keep_going_on_credits", params, beforeSend))
    }

    suspend fun requestBillingStepUp(
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): BillingStepUpResult {
        val params =
            JSONObject().apply {
                sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("session_id", it) }
            }
        return parseBillingStepUp(rpc.call("billing.step_up", params, beforeSend))
    }

    suspend fun fetchFreeTierStatus(beforeSend: () -> Unit = {}): FreeTierStatusSnapshot =
        parseFreeTierStatus(rpc.call("free_tier.status", profileParams(), beforeSend))

    suspend fun provisionFreeTier(beforeSend: () -> Unit = {}): FreeTierStatusSnapshot =
        parseFreeTierStatus(rpc.call("free_tier.provision", profileParams(), beforeSend))

    suspend fun submitFreeTierChallenge(
        challengeToken: String,
        beforeSend: () -> Unit = {},
    ): FreeTierStatusSnapshot {
        val params = profileParams().put("token", challengeToken)
        return parseFreeTierStatus(rpc.call("free_tier.challenge_result", params, beforeSend))
    }

    suspend fun acknowledgeFreeTierNotice(
        noticeId: String? = null,
        beforeSend: () -> Unit = {},
    ): BillingMutationResult {
        val params =
            profileParams().apply {
                noticeId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("notice_id", it) }
            }
        return parseBillingMutation(rpc.call("free_tier.ack_notice", params, beforeSend))
    }

    suspend fun claimFreeTierNudge(beforeSend: () -> Unit = {}): BillingMutationResult =
        parseBillingMutation(rpc.call("free_tier.claim_nudge", profileParams(), beforeSend))

    private fun profileParams(): JSONObject =
        JSONObject().apply {
            profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
        }
}

internal fun parsePortalAccountStatus(obj: JSONObject): PortalAccountStatus {
    val featuresArray = obj.optJSONArray("features")
    val features =
        buildList {
            if (featuresArray != null) {
                for (i in 0 until featuresArray.length()) {
                    val row = featuresArray.optJSONObject(i) ?: continue
                    val label = row.firstNonBlank("label") ?: continue
                    val state = row.firstNonBlank("state") ?: "not configured"
                    add(
                        PortalFeatureStatus(
                            label = label,
                            state = state,
                            managedByNous = state.contains("Nous", ignoreCase = true),
                        ),
                    )
                }
            }
        }
    return PortalAccountStatus(
        supported = true,
        loggedIn = obj.opt("logged_in") == true,
        freeTier = obj.opt("free_tier") == true,
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url"))?.toString(),
        inferenceUrl = safeBillingPortalUrl(obj.firstNonBlank("inference_url"))?.toString(),
        provider = obj.firstNonBlank("provider").orEmpty(),
        features = features,
    )
}

internal fun parseBillingEnvelopeError(obj: JSONObject): BillingEnvelopeError? {
    val ok = obj.opt("ok") != false
    val code = obj.firstNonBlank("error", "code")
    if (ok && code == null) return null
    val resolvedCode = code ?: "internal_error"
    val portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url", "portalUrl"))?.toString()
    val message =
        obj.firstNonBlank("message")?.let(::sanitizeFreeTextHostPaths)?.take(240)
            ?: defaultBillingErrorMessage(resolvedCode)
    val retryAfter = (obj.opt("retry_after") ?: obj.opt("retryAfter")) as? Number
    return BillingEnvelopeError(
        code = resolvedCode,
        message = message,
        portalUrl = portalUrl,
        retryAfterSeconds = retryAfter?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 },
        actor = obj.firstNonBlank("actor"),
        policy = resolveBillingRefusalPolicy(resolvedCode),
    )
}

internal fun parseUsageModel(obj: JSONObject): BillingUsageModel {
    val available = obj.opt("available") == true
    val planBar = obj.optJSONObject("plan_bar")?.let { parseUsageBar(it, UsageBarKind.PLAN) }
    val topupBar = obj.optJSONObject("topup_bar")?.let { parseUsageBar(it, UsageBarKind.TOPUP) }
    val windowBlock = obj.optJSONObject("plan_usage")
    val windowsArr = windowBlock?.optJSONArray("windows") ?: obj.optJSONArray("windows")
    val windows =
        buildList {
            if (windowsArr != null) {
                for (i in 0 until windowsArr.length()) {
                    val row = windowsArr.optJSONObject(i) ?: continue
                    val label = row.firstNonBlank("label") ?: continue
                    val used = (row.opt("used_percent") as? Number)?.toDouble()?.takeIf(Double::isFinite) ?: continue
                    add(
                        UsageWindowGauge(
                            label = label,
                            usedPercent = used.coerceIn(0.0, 100.0),
                            resetsAt = row.firstNonBlank("resets_at", "resetsAt"),
                            remainingDisplay = row.firstNonBlank("remaining_display"),
                            totalDisplay = row.firstNonBlank("total_display"),
                        ),
                    )
                }
            }
        }
    return BillingUsageModel(
        available = available,
        status = obj.firstNonBlank("status"),
        planName = obj.firstNonBlank("plan_name", "planName"),
        renewsAt = obj.firstNonBlank("renews_at", "renewsAt"),
        renewsDisplay = obj.firstNonBlank("renews_display", "renewsDisplay"),
        subscriptionRemainingDisplay = obj.firstNonBlank("subscription_remaining_display"),
        topupRemainingDisplay = obj.firstNonBlank("topup_remaining_display"),
        totalSpendableDisplay = obj.firstNonBlank("total_spendable_display"),
        hasTopup = obj.opt("has_topup") == true || topupBar != null,
        planBar = planBar,
        topupBar = topupBar,
        usageWindowKind = windowBlock?.firstNonBlank("kind"),
        usageWindows = windows,
    )
}

private fun parseUsageBar(
    obj: JSONObject,
    fallbackKind: UsageBarKind,
): UsageBarModel {
    val kind =
        when (obj.firstNonBlank("kind")?.lowercase()) {
            "topup" -> UsageBarKind.TOPUP
            "plan" -> UsageBarKind.PLAN
            else -> fallbackKind
        }
    val pct = (obj.opt("pct_used") as? Number)?.toInt()?.coerceIn(0, 100)
    val fill = (obj.opt("fill_fraction") as? Number)?.toFloat()?.takeIf(Float::isFinite)?.coerceIn(0f, 1f) ?: 0f
    return UsageBarModel(
        kind = kind,
        remainingDisplay = obj.firstNonBlank("remaining_display").orEmpty(),
        totalDisplay = obj.firstNonBlank("total_display").orEmpty(),
        spentDisplay = obj.firstNonBlank("spent_display").orEmpty(),
        pctUsed = pct,
        fillFraction = fill,
    )
}

internal fun parseBillingState(obj: JSONObject): BillingStateSnapshot {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    val usage = obj.optJSONObject("usage")?.let(::parseUsageModel) ?: BillingUsageModel()
    val pmObj = obj.optJSONObject("payment_method") ?: obj.optJSONObject("paymentMethod")
    val paymentMethod =
        pmObj?.let {
            BillingPaymentMethodSummary(
                hasPaymentMethod = it.opt("has_payment_method") != false && it.firstNonBlank("last4") != null,
                brand = it.firstNonBlank("brand"),
                last4 = it.firstNonBlank("last4"),
                expMonth = ((it.opt("exp_month") ?: it.opt("expMonth")) as? Number)?.toInt(),
                expYear = ((it.opt("exp_year") ?: it.opt("expYear")) as? Number)?.toInt(),
            )
        } ?: if (obj.has("has_payment_method")) {
            BillingPaymentMethodSummary(hasPaymentMethod = obj.opt("has_payment_method") == true)
        } else {
            null
        }
    val autoObj = obj.optJSONObject("auto_reload") ?: obj.optJSONObject("auto_top_up")
    val autoReload =
        autoObj?.let {
            BillingAutoReloadConfig(
                enabled = it.opt("enabled") == true,
                thresholdUsd = it.optNumberDouble("threshold_usd", "threshold", "thresholdUsd"),
                topUpAmountUsd =
                    it.optNumberDouble(
                        "reload_to_usd",
                        "top_up_amount",
                        "reloadToUsd",
                        "amount_usd",
                        "reload_amount",
                    ),
                disabledReason = it.firstNonBlank("disabled_reason", "reason"),
            )
        }
    val spendObj = obj.optJSONObject("monthly_spend") ?: obj
    val spendUsd = spendObj.optNumberDouble("current_month_spend_usd", "month_spend_usd", "spent_this_month_usd")
    val capUsd = spendObj.optNumberDouble("monthly_cap_usd", "monthly_limit_usd", "spend_cap_usd")
    val defaultCapUsd = spendObj.optNumberDouble("default_monthly_cap_usd", "default_cap_usd")
    val monthlySpend =
        if (spendUsd != null || capUsd != null || defaultCapUsd != null) {
            BillingMonthlySpendSummary(spendUsd, capUsd, defaultCapUsd)
        } else {
            null
        }
    return BillingStateSnapshot(
        ok = ok,
        usage = usage,
        paymentMethod = paymentMethod,
        autoReload = autoReload,
        keepGoingOnCredits = obj.opt("keep_going_on_credits") as? Boolean,
        monthlySpend = monthlySpend,
        remoteSpendingEnabled = obj.opt("remote_spending_enabled") == true,
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url", "portalUrl"))?.toString(),
        error = error,
    )
}

internal fun parseSubscriptionState(obj: JSONObject): SubscriptionStateSnapshot {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    val currentObj = obj.optJSONObject("current")
    val currentTierId =
        obj.firstNonBlank("current_tier_id", "subscription_type_id")
            ?: currentObj?.firstNonBlank("tier_id", "id", "subscription_type_id")
    val tiersArray = obj.optJSONArray("tiers") ?: obj.optJSONArray("plans") ?: JSONArray()
    val tiers =
        buildList {
            for (i in 0 until tiersArray.length()) {
                val row = tiersArray.optJSONObject(i) ?: continue
                val id = row.firstNonBlank("tier_id", "id", "subscription_type_id") ?: continue
                val isCurrent = row.opt("is_current") == true || id == currentTierId
                if (row.opt("is_enabled") == false && !isCurrent) continue
                val name = row.firstNonBlank("name", "title") ?: id
                val featsArr = row.optJSONArray("features")
                val feats =
                    buildList {
                        if (featsArr != null) {
                            for (j in 0 until featsArr.length()) {
                                (featsArr.opt(j) as? String)?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
                            }
                        }
                    }
                val monthlyCreditsDisplay =
                    row.firstNonBlank("monthly_credits_display", "credits_display")
                        ?: (
                            row.firstNonBlank("monthly_credits")
                                ?: (row.opt("monthly_credits") as? Number)?.toDouble()?.takeIf(Double::isFinite)?.toString()
                        )?.let { raw -> if (raw.startsWith("$")) raw else "$$raw" }
                add(
                    SubscriptionTierOption(
                        id = id,
                        name = name,
                        priceDisplay = row.firstNonBlank("dollars_per_month_display", "price_display", "price") ?: "",
                        monthlyCreditsDisplay = monthlyCreditsDisplay,
                        billingPeriod = row.firstNonBlank("billing_period", "interval"),
                        features = feats,
                        isCurrent = isCurrent,
                        isRecommended = row.opt("recommended") == true || row.opt("is_recommended") == true,
                    ),
                )
            }
        }
    val pendingObj = obj.optJSONObject("pending_change") ?: obj.optJSONObject("pendingChange")
    val pendingChange =
        pendingObj?.let {
            PendingSubscriptionChange(
                kind = it.firstNonBlank("kind", "effect", "type") ?: "change",
                targetTierId = it.firstNonBlank("target_tier_id", "subscription_type_id"),
                targetTierName = it.firstNonBlank("target_tier_name", "name"),
                effectiveAt = it.firstNonBlank("effective_at", "effectiveAt"),
            )
        } ?: currentObj?.let { current ->
            val downgradeName = current.firstNonBlank("pending_downgrade_tier_name")
            when {
                downgradeName != null ->
                    PendingSubscriptionChange(
                        kind = "downgrade",
                        targetTierId = null,
                        targetTierName = downgradeName,
                        effectiveAt = current.firstNonBlank("pending_downgrade_at", "pending_downgrade_display"),
                    )
                current.opt("cancel_at_period_end") == true ->
                    PendingSubscriptionChange(
                        kind = "cancellation",
                        targetTierId = null,
                        targetTierName = null,
                        effectiveAt = current.firstNonBlank("cancellation_effective_at", "cancellation_effective_display"),
                    )
                else -> null
            }
        }
    return SubscriptionStateSnapshot(
        ok = ok,
        currentTierId = currentTierId,
        currentTierName = obj.firstNonBlank("current_tier_name", "plan_name") ?: currentObj?.firstNonBlank("tier_name", "name"),
        status = obj.firstNonBlank("status"),
        renewsAt = obj.firstNonBlank("renews_at", "renewsAt") ?: currentObj?.firstNonBlank("cycle_ends_at"),
        tiers = tiers,
        pendingChange = pendingChange,
        usage = obj.optJSONObject("usage")?.let(::parseUsageModel) ?: BillingUsageModel(),
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url", "portalUrl"))?.toString(),
        error = error,
    )
}

internal fun parseSubscriptionPreview(obj: JSONObject): SubscriptionPreviewResult {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    return SubscriptionPreviewResult(
        ok = ok,
        effect = obj.firstNonBlank("effect"),
        reason = obj.firstNonBlank("reason"),
        currentTierId = obj.firstNonBlank("current_tier_id"),
        currentTierName = obj.firstNonBlank("current_tier_name"),
        targetTierId = obj.firstNonBlank("target_tier_id"),
        targetTierName = obj.firstNonBlank("target_tier_name"),
        monthlyCreditsDelta = obj.firstNonBlank("monthly_credits_delta"),
        amountDueNowCents = (obj.opt("amount_due_now_cents") as? Number)?.toLong(),
        effectiveAt = obj.firstNonBlank("effective_at"),
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url"))?.toString(),
        error = error,
    )
}

internal fun parseBillingMutation(obj: JSONObject): BillingMutationResult {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    return BillingMutationResult(
        ok = ok,
        message = obj.firstNonBlank("message")?.let(::sanitizeFreeTextHostPaths)?.take(200),
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url"))?.toString(),
        error = error,
    )
}

internal fun parseSubscriptionUpgrade(
    obj: JSONObject,
    fallbackKey: String,
): SubscriptionUpgradeResult {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    return SubscriptionUpgradeResult(
        ok = ok,
        status = obj.firstNonBlank("status"),
        targetTierName = obj.firstNonBlank("target_tier_name"),
        recoveryUrl = safeBillingPortalUrl(obj.firstNonBlank("recovery_url", "portal_url"))?.toString(),
        reason = obj.firstNonBlank("reason"),
        idempotencyKey = obj.firstNonBlank("idempotency_key") ?: fallbackKey,
        error = error,
    )
}

internal fun parseBillingCharge(
    obj: JSONObject,
    fallbackKey: String,
): BillingChargeResult {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    return BillingChargeResult(
        ok = ok,
        chargeId = obj.firstNonBlank("charge_id", "chargeId"),
        idempotencyKey = obj.firstNonBlank("idempotency_key") ?: fallbackKey,
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url"))?.toString(),
        error = error,
    )
}

internal fun parseBillingChargeStatus(
    chargeId: String,
    obj: JSONObject,
): BillingChargeStatusResult {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    return BillingChargeStatusResult(
        ok = ok,
        chargeId = chargeId,
        status = obj.firstNonBlank("status"),
        amountUsd = obj.optNumberDouble("amount_usd", "amountUsd"),
        settledAt = obj.firstNonBlank("settled_at", "settledAt"),
        reason = obj.firstNonBlank("reason"),
        error = error,
    )
}

internal fun parseBillingStepUp(obj: JSONObject): BillingStepUpResult {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    return BillingStepUpResult(
        ok = ok,
        granted = obj.opt("granted") == true,
        verificationUrl =
            safeBillingPortalUrl(
                obj.firstNonBlank("verification_uri_complete", "verification_uri", "verification_url"),
            )?.toString(),
        userCode = obj.firstNonBlank("user_code", "userCode"),
        expiresInSeconds = (obj.opt("expires_in") as? Number)?.toInt(),
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url"))?.toString(),
        error = error,
    )
}

internal fun parseFreeTierStatus(obj: JSONObject): FreeTierStatusSnapshot {
    val error = parseBillingEnvelopeError(obj)
    return FreeTierStatusSnapshot(
        supported = true,
        active = obj.opt("active") == true || obj.opt("free_tier") == true,
        claimed = obj.opt("claimed") == true || obj.opt("welcome_claim") == true,
        welcomeTrial = obj.opt("welcome_trial") == true || obj.opt("welcome_claim") == true,
        remainingDisplay = obj.firstNonBlank("remaining_display", "remaining"),
        limitReached = obj.opt("limit_reached") == true || obj.opt("exhausted") == true,
        nudgeText = obj.firstNonBlank("nudge_text", "message")?.let(::sanitizeFreeTextHostPaths)?.take(200),
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url"))?.toString(),
        error = error,
    )
}

private fun JSONObject.optNumberDouble(vararg keys: String): Double? {
    for (key in keys) {
        val raw = opt(key)
        when (raw) {
            is Number -> raw.toDouble().takeIf(Double::isFinite)?.let { return it }
            is String ->
                raw
                    .trim()
                    .toDoubleOrNull()
                    ?.takeIf(Double::isFinite)
                    ?.let { return it }
        }
    }
    return null
}

internal fun defaultBillingErrorMessage(code: String): String =
    when (KnownBillingRefusalCode.fromWire(code)) {
        KnownBillingRefusalCode.AUTO_TOP_UP_DISABLED_FAILURES -> "自动充值因连续扣款失败已停用，请前往 Portal 检查支付方式"
        KnownBillingRefusalCode.CLI_BILLING_DISABLED,
        KnownBillingRefusalCode.REMOTE_SPENDING_DISABLED,
        -> "当前账号未开启应用内扣费，请前往 Nous Portal 开启"
        KnownBillingRefusalCode.CONSENT_REQUIRED -> "需要在 Nous Portal 完成消费授权确认"
        KnownBillingRefusalCode.ENDPOINT_UNAVAILABLE,
        KnownBillingRefusalCode.NETWORK_ERROR,
        KnownBillingRefusalCode.STRIPE_UNAVAILABLE,
        KnownBillingRefusalCode.TEMPORARILY_UNAVAILABLE,
        -> "结算服务暂时不可用，可安全重试且不会重复扣款"
        KnownBillingRefusalCode.IDEMPOTENCY_CONFLICT -> "检测到冲突的提交请求，请刷新最新账单状态"
        KnownBillingRefusalCode.INSUFFICIENT_SCOPE -> "需要重新验证账单操作权限"
        KnownBillingRefusalCode.MONTHLY_CAP_EXCEEDED -> "已达到月度支出上限，请在 Portal 调整上限"
        KnownBillingRefusalCode.NO_PAYMENT_METHOD -> "尚未绑定支付方式，请前往 Nous Portal 添加"
        KnownBillingRefusalCode.ORG_ACCESS_DENIED,
        KnownBillingRefusalCode.ROLE_REQUIRED,
        -> "当前组织角色无权执行计费变更，请前往 Portal 处理"
        KnownBillingRefusalCode.RATE_LIMITED -> "请求过于频繁，请稍后重试"
        KnownBillingRefusalCode.REMOTE_SPENDING_REVOKED -> "远程扣费授权已撤销，请重新连接服务器"
        KnownBillingRefusalCode.SESSION_REVOKED -> "登录已失效，请重新登录 Nous 账号"
        KnownBillingRefusalCode.UPGRADE_CAP_EXCEEDED -> "已超过可升级上限"
        else -> "计费请求未完成，请稍后检查账单状态"
    }
