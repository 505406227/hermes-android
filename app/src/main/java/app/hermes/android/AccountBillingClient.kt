package app.hermes.android

import android.content.Context
import androidx.compose.runtime.Immutable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.time.Instant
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
        BillingRefusalPolicy(BillingRecovery.RETRY, ambiguousMidPoll = true, reuseIdempotencyKey = true),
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
        BillingRefusalPolicy(BillingRecovery.RETRY, ambiguousMidPoll = true, reuseIdempotencyKey = true),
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

internal enum class BillingPaymentMethodKind {
    CARD,
    LINK,
    UNKNOWN,
    NONE,
}

@Immutable
internal data class BillingPaymentMethodSummary(
    val hasPaymentMethod: Boolean,
    val brand: String? = null,
    val last4: String? = null,
    val expMonth: Int? = null,
    val expYear: Int? = null,
    val kind: BillingPaymentMethodKind = if (hasPaymentMethod) BillingPaymentMethodKind.CARD else BillingPaymentMethodKind.NONE,
    val email: String? = null,
    val wallet: String? = null,
    val rawKind: String? = null,
    val resolvedVia: String? = null,
    val display: String? = null,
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
    val isDefaultCeiling: Boolean = false,
    val limitDisplay: String? = null,
    val spentDisplay: String? = null,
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
    val loggedIn: Boolean? = null,
    val freeTierAccount: Boolean = false,
    val freeTierModel: String? = null,
    val orgName: String? = null,
    val orgSlug: String? = null,
    val role: String? = null,
    val isAdmin: Boolean? = null,
    val canChangePlan: Boolean? = null,
    val canCharge: Boolean? = null,
    val cliBillingEnabled: Boolean? = null,
    val balanceUsd: Double? = null,
    val balanceDisplay: String? = null,
    val chargePresetsUsd: List<Double> = emptyList(),
    val chargePresetsDisplay: List<String> = emptyList(),
    val minChargeUsd: Double? = null,
    val maxChargeUsd: Double? = null,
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
    val loggedIn: Boolean? = null,
    val isAdmin: Boolean? = null,
    val canChangePlan: Boolean? = null,
    val paidPlan: Boolean? = null,
    val orgName: String? = null,
    val orgId: String? = null,
    val role: String? = null,
    val context: String? = null,
    val cancelAtPeriodEnd: Boolean? = null,
    val hasPendingDowngrade: Boolean? = null,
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
internal data class BillingStepUpVerification(
    val verificationUrl: String,
    val userCode: String? = null,
) {
    override fun toString(): String = "BillingStepUpVerification(redacted)"
}

@Immutable
internal data class BillingStepUpResult(
    val ok: Boolean,
    val granted: Boolean = false,
    val portalUrl: String? = null,
    val error: BillingEnvelopeError? = null,
) {
    override fun toString(): String = "BillingStepUpResult(ok=$ok, granted=$granted, hasError=${error != null})"
}

internal fun interface BillingStepUpCaller {
    suspend fun callStepUp(
        params: JSONObject,
        onVerification: (BillingStepUpVerification) -> Unit,
        beforeSend: () -> Unit,
    ): JSONObject
}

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
    val isFreeTierAccount: Boolean
        get() = billing?.freeTierAccount == true || portal.freeTier

    val isNousLoggedIn: Boolean
        get() =
            !isFreeTierAccount &&
                billing?.loggedIn != false &&
                (billing?.loggedIn == true || subscription?.loggedIn == true || portal.loggedIn)

    val isSelfHostedWithoutNous: Boolean
        get() = isSelfHostedServer && !isNousLoggedIn && !isFreeTierAccount
}

internal enum class IdempotencyPendingKind {
    RETRYABLE_REFUSAL,
    IN_FLIGHT_UNCONFIRMED,
    AMBIGUOUS_UNCONFIRMED,
    TRACKED_CHARGE_PENDING,
    UPGRADE_REQUIRES_ACTION,
}

@Immutable
internal data class TrackedIdempotencyEntry(
    val action: String,
    val target: String,
    val key: String,
    val pendingKind: IdempotencyPendingKind? = null,
    val chargeId: String? = null,
    val subjectKey: String = "",
)

private val verificationPendingKinds =
    setOf(
        IdempotencyPendingKind.IN_FLIGHT_UNCONFIRMED,
        IdempotencyPendingKind.AMBIGUOUS_UNCONFIRMED,
        IdempotencyPendingKind.TRACKED_CHARGE_PENDING,
        IdempotencyPendingKind.UPGRADE_REQUIRES_ACTION,
    )

private val unconfirmedWritePendingKinds =
    setOf(
        IdempotencyPendingKind.IN_FLIGHT_UNCONFIRMED,
        IdempotencyPendingKind.AMBIGUOUS_UNCONFIRMED,
        IdempotencyPendingKind.UPGRADE_REQUIRES_ACTION,
    )

/** Minimal persisted store for pending charge IDs and unconfirmed billing keys (never stores URLs/codes). */
internal class BillingPendingVerificationStore(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences("hermes_billing_pending_v1", Context.MODE_PRIVATE)

    fun load(): String? = prefs.getString("pending_entries", null)

    fun save(snapshot: String): Boolean =
        runCatching {
            prefs.edit().putString("pending_entries", snapshot).commit()
        }.getOrDefault(false)
}

/**
 * Tracks per-subject, per-target idempotency keys across retryable refusals, ambiguous drops, tracked charges,
 * and SCA upgrades without letting plain overview refreshes clear pending verification state.
 */
internal class BillingIdempotencyCoordinator(
    private val keyGenerator: () -> String = { UUID.randomUUID().toString() },
    private val onChanged: ((String) -> Unit)? = null,
    private val persist: ((String) -> Boolean)? = null,
) {
    private val entries = LinkedHashMap<String, TrackedIdempotencyEntry>()
    private val settledChargeIds = LinkedHashSet<String>()
    private val settledKeys = LinkedHashSet<String>()

    private fun recordBounded(
        set: LinkedHashSet<String>,
        value: String,
        limit: Int = 256,
    ) {
        set.remove(value)
        set.add(value)
        while (set.size > limit) {
            val oldest = set.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else {
                break
            }
        }
    }

    private fun settledChargeToken(
        subjectKey: String,
        chargeId: String,
    ): String = "${subjectKey.trim()}|charge_id:${chargeId.trim()}"

    private fun settledKeyToken(
        subjectKey: String,
        key: String,
    ): String = "${subjectKey.trim()}|settled_key:${key.trim()}"

    fun isChargeTerminal(
        chargeId: String,
        subjectKey: String? = null,
    ): Boolean {
        val cleanId = chargeId.trim()
        if (cleanId.isEmpty()) return false
        return if (subjectKey == null) {
            settledChargeIds.any { it.endsWith("|charge_id:$cleanId") }
        } else {
            settledChargeIds.contains(settledChargeToken(subjectKey, cleanId))
        }
    }

    fun isKeySettled(
        key: String,
        subjectKey: String = "",
    ): Boolean {
        val cleanKey = key.trim()
        return cleanKey.isNotEmpty() && settledKeys.contains(settledKeyToken(subjectKey, cleanKey))
    }

    private fun fp(
        subjectKey: String,
        action: String,
        target: String,
    ): String = "${subjectKey.trim()}|$action:$target"

    private fun notifyChanged(): Boolean {
        val snapshot = encodePendingSnapshot()
        val writer = persist
        if (writer != null) {
            return runCatching { writer.invoke(snapshot) }.getOrDefault(false)
        }
        onChanged?.invoke(snapshot)
        return true
    }

    fun encodePendingSnapshot(): String {
        val arr = JSONArray()
        for (entry in entries.values) {
            if (entry.pendingKind !in verificationPendingKinds) continue
            val obj =
                JSONObject()
                    .put("subject_key", entry.subjectKey)
                    .put("action", entry.action)
                    .put("target", entry.target)
                    .put("key", entry.key)
                    .put("pending_kind", entry.pendingKind?.name.orEmpty())
            entry.chargeId?.let { obj.put("charge_id", it) }
            arr.put(obj)
        }
        return arr.toString()
    }

    fun restorePendingSnapshot(raw: String?) {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val action = obj.optString("action").trim()
            val target = obj.optString("target").trim()
            val key = obj.optString("key").trim()
            val kindName = obj.optString("pending_kind").trim()
            val kind = runCatching { IdempotencyPendingKind.valueOf(kindName) }.getOrNull() ?: continue
            if (kind !in verificationPendingKinds || action.isEmpty() || target.isEmpty() || key.isEmpty()) continue
            val subjectKey = obj.optString("subject_key").trim()
            val chargeId = obj.optString("charge_id").trim().takeIf { it.isNotEmpty() }
            entries[fp(subjectKey, action, target)] =
                TrackedIdempotencyEntry(
                    action = action,
                    target = target,
                    key = key,
                    pendingKind = kind,
                    chargeId = chargeId,
                    subjectKey = subjectKey,
                )
        }
    }

    val hasPendingVerification: Boolean
        get() = entries.values.any { it.pendingKind in verificationPendingKinds }

    fun pendingVerificationKeyFor(
        action: String,
        target: String,
        subjectKey: String = "",
    ): String? = entries[fp(subjectKey, action, target)]?.takeIf { it.pendingKind in verificationPendingKinds }?.key

    fun pendingChargeIdFor(
        action: String,
        target: String,
        subjectKey: String = "",
    ): String? =
        entries[fp(subjectKey, action, target)]
            ?.takeIf { it.pendingKind == IdempotencyPendingKind.TRACKED_CHARGE_PENDING }
            ?.chargeId

    fun trackedChargeById(
        chargeId: String,
        subjectKey: String? = null,
    ): TrackedIdempotencyEntry? =
        entries.values.firstOrNull {
            it.chargeId == chargeId && (subjectKey == null || it.subjectKey == subjectKey.trim())
        }

    fun pendingChargesFor(subjectKey: String): List<TrackedIdempotencyEntry> {
        val cleanSubject = subjectKey.trim()
        return entries.values.filter {
            it.pendingKind == IdempotencyPendingKind.TRACKED_CHARGE_PENDING &&
                !it.chargeId.isNullOrBlank() &&
                it.subjectKey == cleanSubject
        }
    }

    fun pendingUnconfirmedWritesFor(subjectKey: String): List<TrackedIdempotencyEntry> {
        val cleanSubject = subjectKey.trim()
        return entries.values.filter {
            it.pendingKind in unconfirmedWritePendingKinds &&
                it.subjectKey == cleanSubject
        }
    }

    fun hasPendingWriteMatchingScope(
        serverLabel: String?,
        serverUserId: String?,
        botKey: String?,
        action: String,
        target: String,
        requireNonBlankOrgId: Boolean = false,
    ): Boolean {
        val cleanServer = serverLabel?.trim().orEmpty()
        val cleanUser = serverUserId?.trim().orEmpty()
        val cleanBot = botKey?.trim().orEmpty()
        val prefix = "$cleanServer\u001f$cleanUser\u001f"
        return entries.values.any { entry ->
            if (entry.pendingKind !in verificationPendingKinds) return@any false
            if (entry.action != action || entry.target != target) return@any false
            if (!entry.subjectKey.startsWith(prefix)) return@any false
            val parts = entry.subjectKey.split("\u001f")
            if (requireNonBlankOrgId && parts.getOrNull(2).orEmpty().isEmpty()) return@any false
            val entryBot = parts.getOrNull(5).orEmpty()
            cleanBot.isEmpty() || entryBot.isEmpty() || entryBot == cleanBot
        }
    }

    fun pendingOrgNameOnlyEntriesForScope(
        serverLabel: String?,
        serverUserId: String?,
        botKey: String?,
        orgName: String? = null,
        action: String? = null,
        target: String? = null,
    ): List<TrackedIdempotencyEntry> {
        val cleanServer = serverLabel?.trim().orEmpty()
        val cleanUser = serverUserId?.trim().orEmpty()
        val cleanBot = botKey?.trim().orEmpty()
        val cleanOrgName = orgName?.trim().orEmpty()
        return entries.values.filter { entry ->
            if (entry.pendingKind !in verificationPendingKinds) return@filter false
            if (action != null && entry.action != action) return@filter false
            if (target != null && entry.target != target) return@filter false
            val parts = entry.subjectKey.split("\u001f")
            if (parts.getOrNull(0).orEmpty() != cleanServer) return@filter false
            if (parts.getOrNull(1).orEmpty() != cleanUser) return@filter false
            if (parts.getOrNull(2).orEmpty().isNotEmpty()) return@filter false
            val entryOrgName = parts.getOrNull(3).orEmpty()
            if (entryOrgName.isEmpty()) return@filter false
            if (cleanOrgName.isNotEmpty() && !entryOrgName.equals(cleanOrgName, ignoreCase = true)) return@filter false
            parts.getOrNull(5).orEmpty() == cleanBot
        }
    }

    fun adoptPendingOrgNameEntries(
        serverLabel: String?,
        serverUserId: String?,
        botKey: String?,
        orgName: String?,
        targetSubjectKey: String,
        expectedOrgName: String? = null,
    ): Boolean {
        val cleanOrgName = orgName?.trim().orEmpty()
        val cleanExpectedOrgName = expectedOrgName?.trim().orEmpty()
        val cleanTarget = targetSubjectKey.trim()
        if (cleanOrgName.isEmpty() || cleanTarget.isEmpty()) return false
        // Never auto-migrate by a bill/org name that conflicts with the authoritative subscription org name (#1160).
        if (cleanExpectedOrgName.isNotEmpty() && !cleanOrgName.equals(cleanExpectedOrgName, ignoreCase = true)) {
            return false
        }
        val cleanServer = serverLabel?.trim().orEmpty()
        val cleanUser = serverUserId?.trim().orEmpty()
        val cleanBot = botKey?.trim().orEmpty()
        val targetParts = cleanTarget.split("\u001f")
        if (targetParts.getOrNull(0).orEmpty() != cleanServer) return false
        if (targetParts.getOrNull(1).orEmpty() != cleanUser) return false
        if (targetParts.getOrNull(2).orEmpty().isEmpty()) return false
        if (targetParts.getOrNull(5).orEmpty() != cleanBot) return false
        val legacySubjectKey =
            if (cleanBot.isEmpty()) {
                listOf(cleanServer, cleanUser, "", cleanOrgName).joinToString("\u001f")
            } else {
                listOf(cleanServer, cleanUser, "", cleanOrgName, "", cleanBot).joinToString("\u001f")
            }
        if (legacySubjectKey == cleanTarget) return false
        var changed = false
        for ((oldFp, entry) in entries.entries.toList()) {
            if (entry.subjectKey != legacySubjectKey || entry.pendingKind !in verificationPendingKinds) continue
            val newFp = fp(cleanTarget, entry.action, entry.target)
            if (entries.containsKey(newFp)) continue
            entries.remove(oldFp)
            entries[newFp] = entry.copy(subjectKey = cleanTarget)
            changed = true
        }
        if (changed) notifyChanged()
        return changed
    }

    fun recordWriteDispatchedPending(
        action: String,
        target: String,
        key: String,
        subjectKey: String = "",
    ): Boolean {
        val cleanSubject = subjectKey.trim()
        val cleanKey = key.trim()
        // Never re-pend an idempotency key belonging to an already-settled order (#1146).
        if (cleanKey.isNotEmpty() && isKeySettled(cleanKey, cleanSubject)) {
            return false
        }
        val fingerprint = fp(cleanSubject, action, target)
        val existing = entries[fingerprint]
        if (existing?.pendingKind == IdempotencyPendingKind.TRACKED_CHARGE_PENDING && !existing.chargeId.isNullOrBlank()) {
            return true
        }
        val preservedKey = cleanKey.takeIf { it.isNotEmpty() } ?: existing?.key ?: keyGenerator()
        entries[fingerprint] =
            TrackedIdempotencyEntry(
                action = action,
                target = target,
                key = preservedKey,
                pendingKind = IdempotencyPendingKind.IN_FLIGHT_UNCONFIRMED,
                subjectKey = cleanSubject,
            )
        if (!notifyChanged()) {
            if (existing != null) {
                entries[fingerprint] = existing
            } else {
                entries.remove(fingerprint)
            }
            return false
        }
        return true
    }

    fun keyFor(
        action: String,
        target: String,
        subjectKey: String = "",
    ): String {
        val fingerprint = fp(subjectKey, action, target)
        entries[fingerprint]?.let { return it.key }
        val fresh = keyGenerator()
        entries[fingerprint] =
            TrackedIdempotencyEntry(
                action = action,
                target = target,
                key = fresh,
                subjectKey = subjectKey.trim(),
            )
        return fresh
    }

    fun recordChargeAccepted(
        action: String,
        target: String,
        chargeId: String,
        echoedKey: String? = null,
        subjectKey: String = "",
        expectedKey: String? = null,
    ): Boolean {
        val cleanSubject = subjectKey.trim()
        val fingerprint = fp(cleanSubject, action, target)
        val existing = entries[fingerprint]
        val cleanExpectedKey = expectedKey?.trim()?.takeIf(String::isNotEmpty)
        val cleanEchoedKey = echoedKey?.trim()?.takeIf(String::isNotEmpty)
        // Never resurrect or re-pend a cleared settled charge or settled key (#1146).
        if (isChargeTerminal(chargeId, cleanSubject)) return false
        if (cleanExpectedKey != null && isKeySettled(cleanExpectedKey, cleanSubject)) return false
        if (cleanEchoedKey != null && isKeySettled(cleanEchoedKey, cleanSubject)) return false
        // Never let a late callback from an older request overwrite or downgrade the active key (#1139).
        if (existing != null) {
            if (cleanExpectedKey != null && existing.key != cleanExpectedKey) return false
            if (cleanExpectedKey == null && cleanEchoedKey != null && existing.key != cleanEchoedKey) return false
        }
        val preservedKey = cleanEchoedKey ?: existing?.key ?: cleanExpectedKey ?: keyGenerator()
        entries[fingerprint] =
            TrackedIdempotencyEntry(
                action = action,
                target = target,
                key = preservedKey,
                pendingKind = IdempotencyPendingKind.TRACKED_CHARGE_PENDING,
                chargeId = chargeId,
                subjectKey = cleanSubject,
            )
        notifyChanged()
        return true
    }

    fun recordChargeTerminal(
        chargeId: String,
        subjectKey: String? = null,
    ) {
        val cleanId = chargeId.trim()
        if (cleanId.isEmpty()) return
        val cleanSubject = subjectKey?.trim()
        var removed = false
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.chargeId == cleanId && (cleanSubject == null || entry.subjectKey == cleanSubject)) {
                recordBounded(settledChargeIds, settledChargeToken(entry.subjectKey, cleanId))
                if (entry.key.isNotBlank()) {
                    recordBounded(settledKeys, settledKeyToken(entry.subjectKey, entry.key))
                }
                iterator.remove()
                removed = true
            }
        }
        if (!removed) {
            recordBounded(settledChargeIds, settledChargeToken(cleanSubject.orEmpty(), cleanId))
        }
        if (removed) notifyChanged()
    }

    fun recordUpgradeRequiresAction(
        target: String,
        echoedKey: String? = null,
        subjectKey: String = "",
        expectedKey: String? = null,
    ): Boolean {
        val cleanSubject = subjectKey.trim()
        val fingerprint = fp(cleanSubject, "upgrade", target)
        val existing = entries[fingerprint]
        val cleanExpectedKey = expectedKey?.trim()?.takeIf(String::isNotEmpty)
        val cleanEchoedKey = echoedKey?.trim()?.takeIf(String::isNotEmpty)
        if (existing != null) {
            if (cleanExpectedKey != null && existing.key != cleanExpectedKey) return false
            if (cleanExpectedKey == null && cleanEchoedKey != null && existing.key != cleanEchoedKey) return false
        }
        val preservedKey = cleanEchoedKey ?: existing?.key ?: cleanExpectedKey ?: keyGenerator()
        entries[fingerprint] =
            TrackedIdempotencyEntry(
                action = "upgrade",
                target = target,
                key = preservedKey,
                pendingKind = IdempotencyPendingKind.UPGRADE_REQUIRES_ACTION,
                subjectKey = cleanSubject,
            )
        notifyChanged()
        return true
    }

    fun recordUpgradeVerified(
        target: String,
        subjectKey: String = "",
    ) {
        if (entries.remove(fp(subjectKey, "upgrade", target)) != null) {
            notifyChanged()
        }
    }

    fun discardUnconfirmedWithoutChargeId(
        action: String,
        target: String,
        subjectKey: String = "",
    ): Boolean {
        val fingerprint = fp(subjectKey, action, target)
        val entry = entries[fingerprint] ?: return false
        if (entry.pendingKind == IdempotencyPendingKind.TRACKED_CHARGE_PENDING) return false
        entries.remove(fingerprint)
        notifyChanged()
        return true
    }

    fun recordOutcome(
        action: String,
        target: String,
        succeeded: Boolean,
        error: BillingEnvelopeError?,
        ambiguous: Boolean = error?.policy?.ambiguousMidPoll == true,
        echoedKey: String? = null,
        subjectKey: String = "",
        expectedKey: String? = null,
    ) {
        val fingerprint = fp(subjectKey, action, target)
        val existing = entries[fingerprint] ?: return
        val cleanExpectedKey = expectedKey?.trim()?.takeIf(String::isNotEmpty)
        if (cleanExpectedKey != null && isKeySettled(cleanExpectedKey, subjectKey)) {
            return
        }
        if (cleanExpectedKey != null && existing.key != cleanExpectedKey) {
            return
        }
        // Never let a late outcome overwrite or downgrade an already accepted tracked charge with a chargeId (#1131).
        if (existing.pendingKind == IdempotencyPendingKind.TRACKED_CHARGE_PENDING && !existing.chargeId.isNullOrBlank()) {
            return
        }
        if (succeeded) {
            entries.remove(fingerprint)
            notifyChanged()
            return
        }
        val preserved = echoedKey?.trim()?.takeIf { it.isNotEmpty() } ?: existing.key
        when {
            ambiguous -> {
                entries[fingerprint] =
                    existing.copy(
                        key = preserved,
                        pendingKind = IdempotencyPendingKind.AMBIGUOUS_UNCONFIRMED,
                    )
                notifyChanged()
            }
            error?.policy?.reuseIdempotencyKey == true -> {
                val wasPersisted = existing.pendingKind in verificationPendingKinds
                entries[fingerprint] =
                    existing.copy(
                        key = preserved,
                        pendingKind = IdempotencyPendingKind.RETRYABLE_REFUSAL,
                    )
                if (wasPersisted) notifyChanged()
            }
            else -> {
                entries.remove(fingerprint)
                notifyChanged()
            }
        }
    }

    fun clear() {
        settledChargeIds.clear()
        settledKeys.clear()
        if (entries.isNotEmpty()) {
            entries.clear()
            notifyChanged()
        }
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
    private val stepUpCaller: BillingStepUpCaller? = null,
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
        return http
            .newCall(request)
            .awaitResponse(
                onFailure = { ApiException("无法读取账号状态", retryable = true) },
            ) { response ->
                try {
                    if (response.code in setOf(404, 405, 501)) {
                        return@awaitResponse PortalAccountStatus(supported = false)
                    }
                    if (!response.isSuccessful) {
                        throw ApiException(
                            httpMessage(response.code),
                            httpCode = response.code,
                            retryable = response.code == 429 || response.code in 500..599,
                        )
                    }
                    val source = response.body.source()
                    if (response.body.contentLength() > MAX_PORTAL_HTTP_BYTES ||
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
                } catch (error: ApiException) {
                    throw error
                } catch (error: Exception) {
                    when (error) {
                        is JSONException,
                        is IllegalArgumentException,
                        is CharacterCodingException,
                        -> throw ApiException("账号状态格式无效", 502)
                        is IOException -> throw ApiException("读取账号状态失败", 503, retryable = true)
                        else -> throw error
                    }
                }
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
        require(amountUsd.isFinite() && amountUsd > 0.0 && amountUsd <= 1_000_000.0) { "充值金额必须在有效范围内" }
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
        onVerification: (BillingStepUpVerification) -> Unit = {},
        beforeSend: () -> Unit = {},
    ): BillingStepUpResult {
        val params = profileParams()
        val reply =
            stepUpCaller?.callStepUp(params, onVerification, beforeSend)
                ?: rpc.call("billing.step_up", params, beforeSend)
        return parseBillingStepUp(reply)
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
    val retryAfterSeconds = obj.optNumberDouble("retry_after", "retryAfter")?.takeIf { it >= 0.0 }
    return BillingEnvelopeError(
        code = resolvedCode,
        message = message,
        portalUrl = portalUrl,
        retryAfterSeconds = retryAfterSeconds,
        actor = obj.firstNonBlank("actor"),
        policy = resolveBillingRefusalPolicy(resolvedCode),
    )
}

internal fun mergeBillingUsageModels(
    primary: BillingUsageModel,
    fallback: BillingUsageModel,
): BillingUsageModel {
    val seenLabels = HashSet<String>()
    val mergedWindows =
        buildList {
            for (row in primary.usageWindows + fallback.usageWindows) {
                if (seenLabels.add(row.label.lowercase())) add(row)
            }
        }
    return BillingUsageModel(
        available = primary.available || fallback.available,
        status = primary.status ?: fallback.status,
        planName = primary.planName ?: fallback.planName,
        renewsAt = primary.renewsAt ?: fallback.renewsAt,
        renewsDisplay = primary.renewsDisplay ?: fallback.renewsDisplay,
        subscriptionRemainingDisplay =
            primary.subscriptionRemainingDisplay ?: fallback.subscriptionRemainingDisplay,
        topupRemainingDisplay = primary.topupRemainingDisplay ?: fallback.topupRemainingDisplay,
        totalSpendableDisplay = primary.totalSpendableDisplay ?: fallback.totalSpendableDisplay,
        hasTopup = primary.hasTopup || fallback.hasTopup,
        planBar = primary.planBar ?: fallback.planBar,
        topupBar = primary.topupBar ?: fallback.topupBar,
        usageWindowKind = primary.usageWindowKind ?: fallback.usageWindowKind,
        usageWindows = mergedWindows,
    )
}

private fun parseMergedUsageModel(obj: JSONObject): BillingUsageModel {
    val nested = obj.optJSONObject("usage")?.let(::parseUsageModel)
    val topLevel =
        if (obj.has("plan_usage") || obj.has("gauges") || obj.has("windows")) {
            parseUsageModel(obj)
        } else {
            null
        }
    return when {
        nested == null -> topLevel ?: BillingUsageModel()
        topLevel == null -> nested
        else -> mergeBillingUsageModels(nested, topLevel)
    }
}

internal fun parseUsageModel(obj: JSONObject): BillingUsageModel {
    val available = obj.opt("available") == true
    val planBar = obj.optJSONObject("plan_bar")?.let { parseUsageBar(it, UsageBarKind.PLAN) }
    val topupBar = obj.optJSONObject("topup_bar")?.let { parseUsageBar(it, UsageBarKind.TOPUP) }
    val windowBlock = obj.optJSONObject("plan_usage")
    val windowsArr = windowBlock?.optJSONArray("windows") ?: obj.optJSONArray("windows")
    val gaugesArr = windowBlock?.optJSONArray("gauges") ?: obj.optJSONArray("gauges")
    val windows =
        buildList {
            val seenLabels = HashSet<String>()

            fun appendRows(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val label = row.firstNonBlank("label", "title", "name") ?: continue
                    val used =
                        row.optNumberDouble("used_percent", "usedPercent")
                            ?: row.optNumberDouble("left_fraction", "leftFraction")?.let { (1.0 - it) * 100.0 }
                            ?: continue
                    if (!seenLabels.add(label.lowercase())) continue
                    add(
                        UsageWindowGauge(
                            label = label,
                            usedPercent = used.coerceIn(0.0, 100.0),
                            resetsAt = row.optResetTimestamp("resets_at_ms", "resetsAtMs", "resets_at", "resetsAt"),
                            remainingDisplay = row.firstNonBlank("remaining_display"),
                            totalDisplay = row.firstNonBlank("total_display"),
                        ),
                    )
                }
            }
            appendRows(windowsArr)
            appendRows(gaugesArr)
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
    val usage = parseMergedUsageModel(obj)
    val loggedIn = obj.opt("logged_in") as? Boolean
    val freeTierAccount = obj.opt("free_tier_account") == true
    val freeTierModel = obj.firstNonBlank("free_tier_model")
    val orgName = obj.firstNonBlank("org_name")
    val orgSlug = obj.firstNonBlank("org_slug")
    val role = obj.firstNonBlank("role")
    val isAdmin = obj.opt("is_admin") as? Boolean
    val canChangePlan = obj.opt("can_change_plan") as? Boolean
    val canCharge = obj.opt("can_charge") as? Boolean
    val cliBillingEnabled = obj.opt("cli_billing_enabled") as? Boolean
    val balanceUsd = obj.optNumberDouble("balance_usd")
    val balanceDisplay = obj.firstNonBlank("balance_display")
    val presetsArray = obj.optJSONArray("charge_presets")
    val chargePresetsUsd =
        buildList {
            if (presetsArray != null) {
                for (i in 0 until presetsArray.length()) {
                    val raw = presetsArray.opt(i)
                    val parsed =
                        when (raw) {
                            is Number -> raw.toDouble()
                            is String -> raw.trim().removePrefix("$").toDoubleOrNull()
                            else -> null
                        }?.takeIf { it.isFinite() && it > 0.0 }
                    if (parsed != null && parsed !in this) {
                        add(parsed)
                    }
                }
            }
        }
    val presetsDisplayArray = obj.optJSONArray("charge_presets_display")
    val chargePresetsDisplay =
        buildList {
            if (presetsDisplayArray != null) {
                for (i in 0 until presetsDisplayArray.length()) {
                    val item = (presetsDisplayArray.opt(i) as? String)?.trim()?.takeIf(String::isNotEmpty)
                    if (item != null) add(item)
                }
            }
        }
    val minChargeUsd = obj.optNumberDouble("min_usd", "minUsd")?.takeIf { it > 0.0 }
    val maxChargeUsd = obj.optNumberDouble("max_usd", "maxUsd")?.takeIf { it > 0.0 }
    val pmObj = obj.optJSONObject("payment_method") ?: obj.optJSONObject("paymentMethod")
    val cardObj = obj.optJSONObject("card")
    val paymentMethod =
        pmObj?.let(::parsePaymentMethodObject)
            ?: cardObj?.let(::parseCardFallbackObject)
            ?: (obj.opt("has_payment_method") as? Boolean)?.let { has ->
                BillingPaymentMethodSummary(
                    hasPaymentMethod = has,
                    kind = if (has) BillingPaymentMethodKind.UNKNOWN else BillingPaymentMethodKind.NONE,
                )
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
    val spendObj =
        obj.optJSONObject("monthly_cap")
            ?: obj.optJSONObject("monthlyCap")
            ?: obj.optJSONObject("monthly_spend")
            ?: obj
    val spendUsd =
        spendObj.optNumberDouble(
            "spent_this_month_usd",
            "spentThisMonthUsd",
            "current_month_spend_usd",
            "month_spend_usd",
        )
    val capUsd =
        spendObj.optNumberDouble(
            "limit_usd",
            "limitUsd",
            "monthly_cap_usd",
            "monthly_limit_usd",
            "spend_cap_usd",
        )
    val defaultCapUsd = spendObj.optNumberDouble("default_monthly_cap_usd", "default_cap_usd")
    val isDefaultCeiling = spendObj.opt("is_default_ceiling") == true || spendObj.opt("isDefaultCeiling") == true
    val limitDisplay = spendObj.firstNonBlank("limit_display", "limitDisplay")
    val spentDisplay = spendObj.firstNonBlank("spent_display", "spentDisplay")
    val monthlySpend =
        if (spendUsd != null || capUsd != null || defaultCapUsd != null || limitDisplay != null || spentDisplay != null) {
            BillingMonthlySpendSummary(
                currentMonthSpendUsd = spendUsd,
                monthlyCapUsd = capUsd,
                defaultCapUsd = defaultCapUsd,
                isDefaultCeiling = isDefaultCeiling,
                limitDisplay = limitDisplay,
                spentDisplay = spentDisplay,
            )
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
        remoteSpendingEnabled = obj.opt("remote_spending_enabled") == true || cliBillingEnabled == true,
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url", "portalUrl"))?.toString(),
        error = error,
        loggedIn = loggedIn,
        freeTierAccount = freeTierAccount,
        freeTierModel = freeTierModel,
        orgName = orgName,
        orgSlug = orgSlug,
        role = role,
        isAdmin = isAdmin,
        canChangePlan = canChangePlan,
        canCharge = canCharge,
        cliBillingEnabled = cliBillingEnabled,
        balanceUsd = balanceUsd,
        balanceDisplay = balanceDisplay,
        chargePresetsUsd = chargePresetsUsd,
        chargePresetsDisplay = chargePresetsDisplay,
        minChargeUsd = minChargeUsd,
        maxChargeUsd = maxChargeUsd,
    )
}

private fun parsePaymentMethodObject(pmObj: JSONObject): BillingPaymentMethodSummary {
    val rawKind = pmObj.firstNonBlank("kind")?.lowercase()
    return when (rawKind) {
        "link" -> {
            val has = pmObj.opt("has_payment_method") != false
            BillingPaymentMethodSummary(
                hasPaymentMethod = has,
                brand = if (has) "Link" else null,
                last4 = null,
                kind = if (has) BillingPaymentMethodKind.LINK else BillingPaymentMethodKind.NONE,
                email = if (has) pmObj.firstNonBlank("email") else null,
                resolvedVia = pmObj.firstNonBlank("resolved_via", "resolvedVia"),
            )
        }
        "card" -> {
            val last4 = pmObj.firstNonBlank("last4")
            val brand = pmObj.firstNonBlank("brand")
            val has = pmObj.opt("has_payment_method") != false && (last4 != null || brand != null)
            BillingPaymentMethodSummary(
                hasPaymentMethod = has,
                brand = brand,
                last4 = last4,
                expMonth = ((pmObj.opt("exp_month") ?: pmObj.opt("expMonth")) as? Number)?.toInt(),
                expYear = ((pmObj.opt("exp_year") ?: pmObj.opt("expYear")) as? Number)?.toInt(),
                kind = if (has) BillingPaymentMethodKind.CARD else BillingPaymentMethodKind.NONE,
                wallet = pmObj.firstNonBlank("wallet"),
                resolvedVia = pmObj.firstNonBlank("resolved_via", "resolvedVia"),
                display = pmObj.firstNonBlank("display", "masked"),
            )
        }
        null -> {
            val last4 = pmObj.firstNonBlank("last4")
            val brand = pmObj.firstNonBlank("brand")
            val isLinkBrand = brand.equals("link", ignoreCase = true) && last4 == null
            val has = pmObj.opt("has_payment_method") != false && (last4 != null || brand != null)
            BillingPaymentMethodSummary(
                hasPaymentMethod = has,
                brand = brand,
                last4 = last4,
                expMonth = ((pmObj.opt("exp_month") ?: pmObj.opt("expMonth")) as? Number)?.toInt(),
                expYear = ((pmObj.opt("exp_year") ?: pmObj.opt("expYear")) as? Number)?.toInt(),
                kind =
                    when {
                        !has -> BillingPaymentMethodKind.NONE
                        isLinkBrand -> BillingPaymentMethodKind.LINK
                        else -> BillingPaymentMethodKind.CARD
                    },
                email = pmObj.firstNonBlank("email"),
                wallet = pmObj.firstNonBlank("wallet"),
                resolvedVia = pmObj.firstNonBlank("resolved_via", "resolvedVia"),
                display = pmObj.firstNonBlank("display", "masked"),
            )
        }
        else -> {
            val has = pmObj.opt("has_payment_method") != false
            BillingPaymentMethodSummary(
                hasPaymentMethod = has,
                kind = if (has) BillingPaymentMethodKind.UNKNOWN else BillingPaymentMethodKind.NONE,
                rawKind = pmObj.firstNonBlank("raw_kind", "rawKind") ?: rawKind,
                resolvedVia = pmObj.firstNonBlank("resolved_via", "resolvedVia"),
            )
        }
    }
}

private fun parseCardFallbackObject(cardObj: JSONObject): BillingPaymentMethodSummary? {
    val brand = cardObj.firstNonBlank("brand")
    val last4 = cardObj.firstNonBlank("last4")
    val display = cardObj.firstNonBlank("display", "masked")
    val resolvedVia = cardObj.firstNonBlank("resolved_via", "resolvedVia")
    if (brand == null && last4 == null && display == null) return null
    val isLink = brand.equals("link", ignoreCase = true) && last4 == null
    return BillingPaymentMethodSummary(
        hasPaymentMethod = true,
        brand = brand,
        last4 = last4,
        kind = if (isLink) BillingPaymentMethodKind.LINK else BillingPaymentMethodKind.CARD,
        resolvedVia = resolvedVia,
        display = display,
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
    val cancelAtPeriodEnd =
        when {
            currentObj?.has("cancel_at_period_end") == true ->
                currentObj.opt("cancel_at_period_end") as? Boolean
            obj.has("cancel_at_period_end") ->
                obj.opt("cancel_at_period_end") as? Boolean
            else -> null
        }
    val hasPendingDowngrade =
        when {
            currentObj != null &&
                (currentObj.has("pending_downgrade_tier_name") || currentObj.has("pending_downgrade_tier_id")) ->
                currentObj.firstNonBlank("pending_downgrade_tier_name") != null ||
                    currentObj.firstNonBlank("pending_downgrade_tier_id") != null
            pendingObj != null ->
                pendingObj.firstNonBlank("kind", "effect", "type")?.equals("downgrade", ignoreCase = true) == true
            obj.has("pending_change") -> false
            else -> null
        }
    return SubscriptionStateSnapshot(
        ok = ok,
        currentTierId = currentTierId,
        currentTierName = obj.firstNonBlank("current_tier_name", "plan_name") ?: currentObj?.firstNonBlank("tier_name", "name"),
        status = obj.firstNonBlank("status"),
        renewsAt = obj.firstNonBlank("renews_at", "renewsAt") ?: currentObj?.firstNonBlank("cycle_ends_at"),
        tiers = tiers,
        pendingChange = pendingChange,
        usage = parseMergedUsageModel(obj),
        portalUrl = safeBillingPortalUrl(obj.firstNonBlank("portal_url", "portalUrl"))?.toString(),
        error = error,
        loggedIn = obj.opt("logged_in") as? Boolean,
        isAdmin = obj.opt("is_admin") as? Boolean,
        canChangePlan = obj.opt("can_change_plan") as? Boolean,
        paidPlan = obj.opt("paid_plan") as? Boolean,
        orgName = obj.firstNonBlank("org_name"),
        orgId = obj.firstNonBlank("org_id"),
        role = obj.firstNonBlank("role"),
        context = obj.firstNonBlank("context"),
        cancelAtPeriodEnd = cancelAtPeriodEnd,
        hasPendingDowngrade = hasPendingDowngrade,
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

internal fun parseBillingStepUpVerification(payload: JSONObject): BillingStepUpVerification? {
    val url = safeBillingPortalUrl(payload.firstNonBlank("verification_url"))?.toString() ?: return null
    val code = payload.firstNonBlank("user_code")?.takeIf { it.length <= 64 && it.none(Char::isISOControl) }
    return BillingStepUpVerification(verificationUrl = url, userCode = code)
}

internal fun parseBillingStepUp(obj: JSONObject): BillingStepUpResult {
    val error = parseBillingEnvelopeError(obj)
    val ok = obj.opt("ok") != false && error == null
    return BillingStepUpResult(
        ok = ok,
        granted = obj.opt("granted") == true,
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

private fun JSONObject.optResetTimestamp(vararg keys: String): String? {
    for (key in keys) {
        val raw = opt(key)
        when (raw) {
            is Number -> {
                val value = raw.toDouble()
                if (value.isFinite() && value > 0.0) {
                    return runCatching { Instant.ofEpochMilli(value.toLong()).toString() }.getOrNull()
                }
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) continue
                val millis = trimmed.toLongOrNull()?.takeIf { it > 0L && trimmed.all(Char::isDigit) }
                if (millis != null) {
                    return runCatching { Instant.ofEpochMilli(millis).toString() }.getOrNull()
                }
                return trimmed
            }
        }
    }
    return null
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
        KnownBillingRefusalCode.NETWORK_ERROR ->
            "连接结算服务中断，无法确认是否扣款。请先查看账单状态，或按原请求重试"
        KnownBillingRefusalCode.ENDPOINT_UNAVAILABLE,
        KnownBillingRefusalCode.STRIPE_UNAVAILABLE,
        KnownBillingRefusalCode.TEMPORARILY_UNAVAILABLE,
        -> "结算服务暂时不可用，本次未完成扣款，请按提示等待后使用原请求重试"
        KnownBillingRefusalCode.IDEMPOTENCY_CONFLICT -> "检测到冲突的提交请求，请刷新最新账单状态"
        KnownBillingRefusalCode.INSUFFICIENT_SCOPE -> "需要重新验证账单操作权限"
        KnownBillingRefusalCode.MONTHLY_CAP_EXCEEDED -> "已达到月度支出上限，请在 Portal 调整上限"
        KnownBillingRefusalCode.NO_PAYMENT_METHOD -> "尚未绑定支付方式，请前往 Nous Portal 添加"
        KnownBillingRefusalCode.ORG_ACCESS_DENIED,
        KnownBillingRefusalCode.ROLE_REQUIRED,
        -> "当前组织角色无权执行计费变更，请前往 Portal 处理"
        KnownBillingRefusalCode.RATE_LIMITED -> "请求过于频繁，请稍后重试"
        KnownBillingRefusalCode.REMOTE_SPENDING_REVOKED -> "远程扣费授权已撤销，请前往 Nous 授权页重新连接"
        KnownBillingRefusalCode.SESSION_REVOKED -> "登录已失效，请重新登录 Nous 账号"
        KnownBillingRefusalCode.UPGRADE_CAP_EXCEEDED -> "已超过可升级上限"
        else -> "计费请求未完成，请稍后检查账单状态"
    }
