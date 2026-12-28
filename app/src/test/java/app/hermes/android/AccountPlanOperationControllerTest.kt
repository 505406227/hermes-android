package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AccountPlanOperationControllerTest {
    private class FakeAccountPlanActions : AccountPlanActions {
        var refreshCalls = 0
        var openPortalCalls = 0
        var signInCalls = 0
        var signOutCalls = 0
        var reconnectCalls = 0
        val previewCalls = mutableListOf<String>()
        val upgradeCalls = mutableListOf<Pair<String, String>>()
        val scheduleCalls = mutableListOf<Pair<String?, Boolean>>()
        var resumeCalls = 0
        val topUpCalls = mutableListOf<Pair<Double, String>>()
        val pollCalls = mutableListOf<String>()
        val autoReloadCalls = mutableListOf<Triple<Boolean, Double?, Double?>>()
        val keepGoingCalls = mutableListOf<Boolean>()
        var stepUpCalls = 0
        var freeTierCalls = 0

        var refreshResult: () -> Result<Unit> = { Result.success(Unit) }
        var signOutResult: () -> Result<Unit> = { Result.success(Unit) }
        var previewResult: (String) -> Result<SubscriptionPreviewResult> = { tierId ->
            Result.success(SubscriptionPreviewResult(ok = true, targetTierId = tierId, effect = "charge_now"))
        }
        var upgradeResult: (String, String) -> Result<SubscriptionUpgradeResult> = { _, key ->
            Result.success(SubscriptionUpgradeResult(ok = true, idempotencyKey = key))
        }
        var topUpResult: (Double, String) -> Result<BillingChargeResult> = { _, key ->
            Result.success(BillingChargeResult(ok = true, chargeId = "chg_1", idempotencyKey = key))
        }
        var pollResult: (String) -> Result<BillingChargeStatusResult> = { id ->
            Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "settled"))
        }
        var autoReloadResult: (Boolean, Double?, Double?) -> Result<BillingMutationResult> = { _, _, _ ->
            Result.success(BillingMutationResult(ok = true))
        }

        override suspend fun refresh(): Result<Unit> {
            refreshCalls++
            return refreshResult()
        }

        override suspend fun openPortalInBrowser(url: HttpUrl): Result<Unit> {
            openPortalCalls++
            return Result.success(Unit)
        }

        override suspend fun signInNous(): Result<Unit> {
            signInCalls++
            return Result.success(Unit)
        }

        override suspend fun signOutCurrentServer(): Result<Unit> {
            signOutCalls++
            return signOutResult()
        }

        override suspend fun reconnectServer(): Result<Unit> {
            reconnectCalls++
            return Result.success(Unit)
        }

        override suspend fun previewTierChange(tierId: String): Result<SubscriptionPreviewResult> {
            previewCalls += tierId
            return previewResult(tierId)
        }

        override suspend fun confirmTierUpgrade(
            tierId: String,
            idempotencyKey: String,
        ): Result<SubscriptionUpgradeResult> {
            upgradeCalls += tierId to idempotencyKey
            return upgradeResult(tierId, idempotencyKey)
        }

        override suspend fun scheduleTierChange(
            tierId: String?,
            cancel: Boolean,
        ): Result<BillingMutationResult> {
            scheduleCalls += tierId to cancel
            return Result.success(BillingMutationResult(ok = true))
        }

        override suspend fun resumeSubscription(): Result<BillingMutationResult> {
            resumeCalls++
            return Result.success(BillingMutationResult(ok = true))
        }

        override suspend fun startTopUp(
            amountUsd: Double,
            idempotencyKey: String,
        ): Result<BillingChargeResult> {
            topUpCalls += amountUsd to idempotencyKey
            return topUpResult(amountUsd, idempotencyKey)
        }

        override suspend fun pollCharge(chargeId: String): Result<BillingChargeStatusResult> {
            pollCalls += chargeId
            return pollResult(chargeId)
        }

        override suspend fun updateAutoReload(
            enabled: Boolean,
            thresholdUsd: Double?,
            topUpAmountUsd: Double?,
        ): Result<BillingMutationResult> {
            autoReloadCalls += Triple(enabled, thresholdUsd, topUpAmountUsd)
            return autoReloadResult(enabled, thresholdUsd, topUpAmountUsd)
        }

        override suspend fun updateKeepGoingOnCredits(enabled: Boolean): Result<BillingMutationResult> {
            keepGoingCalls += enabled
            return Result.success(BillingMutationResult(ok = true))
        }

        override suspend fun requestStepUp(): Result<BillingStepUpResult> {
            stepUpCalls++
            return Result.success(BillingStepUpResult(ok = true, granted = true))
        }

        override suspend fun provisionOrClaimFreeTier(): Result<FreeTierStatusSnapshot> {
            freeTierCalls++
            return Result.success(FreeTierStatusSnapshot(supported = true, active = true))
        }
    }

    private fun sequentialCoordinator(): BillingIdempotencyCoordinator {
        var seq = 0
        return BillingIdempotencyCoordinator { "key-${++seq}" }
    }

    @Test
    fun rejectedTopUpFollowedByRefreshFailureNeverReplaysTopUpOnRetry() =
        runTest {
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        error = BillingEnvelopeError("no_payment_method", "No payment method"),
                    ),
                )
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())

            controller.executeTopUp(25.0)
            assertEquals(listOf(25.0 to "key-1"), actions.topUpCalls)
            assertEquals(BoundRetryAction.None, controller.localBoundError?.retryAction)
            assertFalse(controller.idempotency.hasPendingVerification)
            assertNull(retryButtonLabel(controller.localBoundError!!))

            // Sub-path A: pull-to-refresh returns Result.failure(IOException).
            actions.refreshResult = { Result.failure(IOException("offline")) }
            controller.refresh()
            val bannerA = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(bannerA)
            assertEquals(AccountPlanOperation.Refresh, bannerA!!.operation)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), bannerA.retryAction)
            assertFalse(bannerA.isSafeIdempotentWriteRetry)
            assertEquals("重试", retryButtonLabel(bannerA))

            actions.refreshResult = { Result.success(Unit) }
            controller.retry(bannerA)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(2, actions.refreshCalls)

            // Sub-path B: refresh returns Result.success(Unit) while state.lastError carries temporarily_unavailable.
            controller.refresh()
            val stateWithError =
                AccountPlanUiState(
                    lastError = BillingEnvelopeError("temporarily_unavailable", "timeout"),
                )
            val bannerB = controller.effectiveBoundError(stateWithError)
            assertNotNull(bannerB)
            assertEquals(AccountPlanOperation.Refresh, bannerB!!.operation)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), bannerB.retryAction)
            assertFalse(bannerB.isSafeIdempotentWriteRetry)
            assertEquals("重试", retryButtonLabel(bannerB))

            controller.retry(bannerB)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(4, actions.refreshCalls)
        }

    @Test
    fun tierIdParsedFromUpstreamV112AndQuoteFailureRetriesOnlyQuoteRead() =
        runTest {
            val subscriptionJson =
                JSONObject()
                    .put(
                        "current",
                        JSONObject()
                            .put("tier_id", "tier_pro")
                            .put("tier_name", "Pro"),
                    ).put(
                        "tiers",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("tier_id", "tier_pro")
                                    .put("name", "Pro")
                                    .put("tier_order", 1)
                                    .put("dollars_per_month_display", "$20")
                                    .put("monthly_credits", "22")
                                    .put("is_current", true)
                                    .put("is_enabled", true),
                            ).put(
                                JSONObject()
                                    .put("tier_id", "tier_max")
                                    .put("name", "Max")
                                    .put("tier_order", 2)
                                    .put("dollars_per_month_display", "$100")
                                    .put("monthly_credits", "110")
                                    .put("is_current", false)
                                    .put("is_enabled", true),
                            ),
                    )
            val subscription = parseSubscriptionState(subscriptionJson)
            assertEquals(listOf("tier_pro", "tier_max"), subscription.tiers.map { it.id })
            assertEquals("$100", subscription.tiers[1].priceDisplay)
            assertTrue(subscription.tiers[0].isCurrent)
            assertFalse(subscription.tiers[1].isCurrent)

            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        error = BillingEnvelopeError("no_payment_method", "No card"),
                    ),
                )
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.executeTopUp(25.0)
            assertEquals(1, actions.topUpCalls.size)

            actions.previewResult = { Result.failure(IOException("quote timeout")) }
            controller.previewTier(subscription.tiers[1].id)
            val banner = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(banner)
            assertEquals(AccountPlanOperation.PreviewTier("tier_max"), banner!!.operation)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.PreviewTier("tier_max")), banner.retryAction)
            assertFalse(banner.isSafeIdempotentWriteRetry)
            assertNull(controller.previewDialog)

            actions.previewResult = { tierId ->
                Result.success(SubscriptionPreviewResult(ok = true, targetTierId = tierId, effect = "charge_now"))
            }
            controller.retry(banner)
            assertEquals(listOf("tier_max", "tier_max"), actions.previewCalls)
            assertEquals(1, actions.topUpCalls.size)
            assertTrue(actions.upgradeCalls.isEmpty())
            assertEquals(0, actions.refreshCalls)
            assertEquals("tier_max", controller.previewDialog?.targetTierId)
            assertEquals("charge_now", controller.previewDialog?.effect)
        }

    @Test
    fun autoReloadFailureNeverReplaysStaleRejectedTopUpClosure() =
        runTest {
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        error = BillingEnvelopeError("no_payment_method", "No card"),
                    ),
                )
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.executeTopUp(25.0)
            assertEquals(1, actions.topUpCalls.size)

            // Refusal on updateAutoReload -> BoundRetryAction.None.
            actions.autoReloadResult = { _, _, _ ->
                Result.success(
                    BillingMutationResult(
                        ok = false,
                        error = BillingEnvelopeError("validation_failed", "Invalid threshold"),
                    ),
                )
            }
            controller.updateAutoReload(enabled = true, thresholdUsd = 5.0, topUpAmountUsd = 25.0)
            val refusalBanner = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(refusalBanner)
            assertEquals(BoundRetryAction.None, refusalBanner!!.retryAction)
            controller.retry(refusalBanner)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(1, actions.autoReloadCalls.size)

            // Transport failure on updateAutoReload -> VerifyReconcile(Refresh), never replays TopUp or autoReload.
            actions.autoReloadResult = { _, _, _ -> Result.failure(IOException("timeout")) }
            controller.updateAutoReload(enabled = true, thresholdUsd = 10.0, topUpAmountUsd = 40.0)
            val transportBanner = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(transportBanner)
            assertTrue(transportBanner!!.retryAction is BoundRetryAction.VerifyReconcile)
            assertTrue(transportBanner.requiresVerification)
            assertEquals("刷新确认状态", retryButtonLabel(transportBanner))
            controller.retry(transportBanner)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(2, actions.autoReloadCalls.size)
            assertEquals(1, actions.refreshCalls)
        }

    @Test
    fun ambiguousTopUpPreservesKeyAndForcesRefreshWhileServerRetryReusesSameKey() =
        runTest {
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ -> Result.failure(IOException("socket closed after write")) }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())

            controller.executeTopUp(25.0)
            assertEquals(listOf(25.0 to "key-1"), actions.topUpCalls)
            val banner = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(banner)
            assertTrue(banner!!.retryAction is BoundRetryAction.VerifyReconcile)
            assertTrue(banner.requiresVerification)
            assertTrue(controller.idempotency.hasPendingVerification)
            assertEquals("key-1", controller.idempotency.keyFor("charge", "25.00"))
            assertEquals("刷新确认状态", retryButtonLabel(banner))

            // Failed refresh must NOT clear ambiguous verification state or drop VerifyReconcile.
            actions.refreshResult = { Result.failure(IOException("billing read failed")) }
            controller.retry(banner)
            assertEquals(1, actions.refreshCalls)
            assertEquals(1, actions.topUpCalls.size)
            assertTrue(controller.idempotency.hasPendingVerification)
            val stillPending = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(stillPending)
            assertTrue(stillPending!!.retryAction is BoundRetryAction.VerifyReconcile)
            assertTrue(stillPending.requiresVerification)
            assertEquals("刷新确认状态", retryButtonLabel(stillPending))

            // Once refresh succeeds, reconciliation clears pending flag while keeping pinned key-1.
            actions.refreshResult = { Result.success(Unit) }
            controller.retry(stillPending)
            assertEquals(2, actions.refreshCalls)
            assertEquals(1, actions.topUpCalls.size)
            assertFalse(controller.idempotency.hasPendingVerification)
            assertEquals("key-1", controller.idempotency.keyFor("charge", "25.00"))

            // Server-confirmed transient refusal (stripe_unavailable) binds SafeRetryIdempotentWrite with exact same key-1.
            actions.topUpResult = { _, _ ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        idempotencyKey = "key-1",
                        error = BillingEnvelopeError("stripe_unavailable", "Temporary error"),
                    ),
                )
            }
            controller.executeTopUp(25.0)
            val retryBanner = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(retryBanner)
            assertTrue(retryBanner!!.isSafeIdempotentWriteRetry)
            assertEquals("安全重试", retryButtonLabel(retryBanner))

            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_ok", idempotencyKey = key))
            }
            controller.retry(retryBanner)
            assertEquals(
                listOf(25.0 to "key-1", 25.0 to "key-1", 25.0 to "key-1"),
                actions.topUpCalls,
            )
            assertEquals(listOf("chg_ok"), actions.pollCalls)
        }

    @Test
    fun subscriptionPreviewEffectClassifiesUpstreamOutcomesAndFailsClosed() {
        val chargeNow = classifySubscriptionPreviewEffect("charge_now")
        assertTrue(chargeNow.isChargeNow && chargeNow.actionable)
        assertEquals("确认升级", chargeNow.confirmLabel)

        val legacyUpgrade = classifySubscriptionPreviewEffect("upgrade")
        assertTrue(legacyUpgrade.isChargeNow && legacyUpgrade.actionable)

        val scheduled = classifySubscriptionPreviewEffect("scheduled")
        assertTrue(scheduled.isScheduled && scheduled.actionable)
        assertEquals("预约切换", scheduled.confirmLabel)

        val noOp = classifySubscriptionPreviewEffect("no_op")
        assertTrue(noOp.isNoOp && !noOp.actionable)

        val blocked = classifySubscriptionPreviewEffect("blocked")
        assertTrue(blocked.isBlocked && !blocked.actionable)

        val unknown = classifySubscriptionPreviewEffect("unknown_future_mode")
        assertFalse(unknown.actionable || unknown.isChargeNow || unknown.isScheduled)

        val missing = classifySubscriptionPreviewEffect(null)
        assertFalse(missing.actionable || missing.isChargeNow || missing.isScheduled)
    }

    @Test
    fun signOutCurrentServerImpactIsHonestAndFailureNeverReplaysStaleTopUp() =
        runTest {
            val withHost = signOutCurrentServerImpact("https://hermes.example.com")
            assertTrue(withHost.contains("https://hermes.example.com"))
            assertTrue(withHost.contains("本机登录凭据与手机能力授权"))
            assertTrue(withHost.contains("不会退出服务器上的 Nous 账号"))

            val fallback = signOutCurrentServerImpact(null)
            assertTrue(fallback.contains("当前服务器"))
            assertTrue(fallback.contains("不会退出服务器上的 Nous 账号"))

            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        error = BillingEnvelopeError("no_payment_method", "No card"),
                    ),
                )
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.executeTopUp(25.0)
            assertEquals(1, actions.topUpCalls.size)

            actions.signOutResult = { Result.failure(IOException("sign out failed")) }
            controller.openSignOutDialog()
            assertTrue(controller.showSignOutServerDialog)
            controller.signOutCurrentServer()
            assertFalse(controller.showSignOutServerDialog)
            assertEquals(1, actions.signOutCalls)
            val banner = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(banner)
            assertEquals(AccountPlanOperation.SignOutCurrentServer, banner!!.operation)
            assertTrue(banner.retryAction is BoundRetryAction.VerifyReconcile)
            controller.retry(banner)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(1, actions.signOutCalls)
            assertEquals(1, actions.refreshCalls)
        }
}
