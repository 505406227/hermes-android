package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AccountPlanOperationControllerTest {
    private class FakeAccountPlanActions : AccountPlanActions {
        val openPortalUrls = mutableListOf<String>()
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

        var openPortalResult: (HttpUrl) -> Result<Unit> = { Result.success(Unit) }
        var refreshResult: () -> Result<Unit> = { Result.success(Unit) }
        var signOutResult: () -> Result<Unit> = { Result.success(Unit) }
        var previewResult: suspend (String) -> Result<SubscriptionPreviewResult> = { tierId ->
            Result.success(SubscriptionPreviewResult(ok = true, targetTierId = tierId, effect = "charge_now"))
        }
        var upgradeResult: suspend (String, String) -> Result<SubscriptionUpgradeResult> = { _, key ->
            Result.success(SubscriptionUpgradeResult(ok = true, idempotencyKey = key))
        }
        var topUpResult: suspend (Double, String) -> Result<BillingChargeResult> = { _, key ->
            Result.success(BillingChargeResult(ok = true, chargeId = "chg_1", idempotencyKey = key))
        }
        var pollResult: suspend (String) -> Result<BillingChargeStatusResult> = { id ->
            Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "settled"))
        }
        var autoReloadResult: (Boolean, Double?, Double?) -> Result<BillingMutationResult> = { _, _, _ ->
            Result.success(BillingMutationResult(ok = true))
        }
        var stepUpHandler: suspend ((BillingStepUpVerification) -> Unit) -> Result<BillingStepUpResult> = {
            Result.success(BillingStepUpResult(ok = true, granted = true))
        }

        override suspend fun refresh(): Result<Unit> {
            refreshCalls++
            return refreshResult()
        }

        override suspend fun openPortalInBrowser(url: HttpUrl): Result<Unit> {
            openPortalCalls++
            openPortalUrls += url.toString()
            return openPortalResult(url)
        }

        override suspend fun signInNous(): Result<Unit> {
            signInCalls++
            return Result.success(Unit)
        }

        override suspend fun signOutCurrentServer(): Result<Unit> {
            signOutCalls++
            return signOutResult()
        }

        override suspend fun reconnectNous(): Result<Unit> {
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

        override suspend fun requestStepUp(onVerification: (BillingStepUpVerification) -> Unit): Result<BillingStepUpResult> {
            stepUpCalls++
            return stepUpHandler(onVerification)
        }

        override suspend fun provisionOrClaimFreeTier(): Result<FreeTierStatusSnapshot> {
            freeTierCalls++
            return Result.success(FreeTierStatusSnapshot(supported = true, active = true))
        }
    }

    private val defaultSubject = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
    private val defaultSub = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")

    private fun AccountPlanOperationController.bindDefaultSubject(): AccountPlanOperationController =
        apply { reconcileObservedSubscription(defaultSub, defaultSubject) }

    private fun sequentialCoordinator(): BillingIdempotencyCoordinator {
        var seq = 0
        return BillingIdempotencyCoordinator(keyGenerator = { "key-${++seq}" })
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
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()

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
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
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
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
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
            assertEquals("查看账单状态", retryButtonLabel(transportBanner))
            controller.retry(transportBanner)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(2, actions.autoReloadCalls.size)
            assertEquals(1, actions.refreshCalls)
        }

    @Test
    fun ambiguousTopUpPreservesKeyAndForcesRefreshWhileServerRetryReusesSameKey() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ -> Result.failure(IOException("socket closed after write")) }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A"),
                subjectA,
            )

            controller.executeTopUp(25.0)
            assertEquals(listOf(25.0 to "key-1"), actions.topUpCalls)
            val banner = controller.effectiveBoundError(AccountPlanUiState())
            assertNotNull(banner)
            assertTrue(banner!!.retryAction is BoundRetryAction.VerifyReconcile)
            assertTrue(banner.requiresVerification)
            assertTrue(controller.idempotency.hasPendingVerification)
            assertEquals("key-1", controller.idempotency.keyFor("charge", "25.00", subjectKey = subjectA.storageKey()))
            assertEquals("查看账单状态", retryButtonLabel(banner))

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
            assertEquals("查看账单状态", retryButtonLabel(stillPending))

            // Plain overview refresh MUST NOT clear ambiguous verification state for an untracked write.
            actions.refreshResult = { Result.success(Unit) }
            controller.retry(stillPending)
            assertEquals(2, actions.refreshCalls)
            assertEquals(1, actions.topUpCalls.size)
            assertTrue(controller.idempotency.hasPendingVerification)
            assertEquals(
                "key-1",
                controller.idempotency.pendingVerificationKeyFor("charge", "25.00", subjectKey = subjectA.storageKey()),
            )
            assertEquals("key-1", controller.idempotency.keyFor("charge", "25.00", subjectKey = subjectA.storageKey()))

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
            assertEquals("使用原请求重试", retryButtonLabel(retryBanner))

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
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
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

    @Test
    fun pendingChangeCopyNeverExposesRawCancellationOrGenericUndo() {
        val cancel = PendingSubscriptionChange(kind = "cancellation", effectiveAt = "2027-02-01")
        assertFalse(pendingChangeBannerTitle(cancel).contains("cancellation", ignoreCase = true))
        assertEquals("恢复自动续费", pendingChangeActionLabel(cancel))

        val downgrade = PendingSubscriptionChange(kind = "downgrade", targetTierName = "Starter", effectiveAt = "2027-02-01")
        assertTrue(pendingChangeBannerTitle(downgrade).contains("Starter"))
        assertEquals("取消预约降级", pendingChangeActionLabel(downgrade))
        assertFalse(pendingChangeActionLabel(downgrade).contains("撤销变更"))

        val unknown = PendingSubscriptionChange(kind = "future_kind")
        assertFalse(pendingChangeBannerTitle(unknown).contains("future_kind"))
        assertFalse(pendingChangeActionLabel(unknown).contains("撤销变更"))
    }

    @Test
    fun resumeSubscriptionRequiresConfirmationShowsExactTierAndConsequenceAndCancelIsZeroWrite() {
        val actions = FakeAccountPlanActions()
        val controller = AccountPlanOperationController(actions, sequentialCoordinator())
        val proTier = SubscriptionTierOption(id = "tier_pro", name = "Pro", priceDisplay = "$20/月", isCurrent = true)
        val cancelSub =
            SubscriptionStateSnapshot(
                ok = true,
                currentTierId = "tier_pro",
                currentTierName = "Pro",
                tiers = listOf(proTier),
                pendingChange = PendingSubscriptionChange(kind = "cancellation", effectiveAt = "2027-02-01"),
            )

        controller.openResumeDialog(cancelSub)
        assertEquals(0, actions.resumeCalls)
        val cancelTarget = controller.resumeConfirmDialog
        assertNotNull(cancelTarget)
        val cancelImpact = resumeSubscriptionImpact(cancelTarget!!)
        assertTrue(cancelImpact.contains("Pro"))
        assertTrue(cancelImpact.contains("$20/月"))
        assertTrue(cancelImpact.contains("2027-02-01"))
        assertTrue(cancelImpact.contains("恢复后续账单周期"))
        assertTrue(cancelImpact.contains("自动续费"))

        controller.dismissResumeDialog()
        assertEquals(0, actions.resumeCalls)
        assertNull(controller.resumeConfirmDialog)

        val downgradeSub =
            cancelSub.copy(
                pendingChange =
                    PendingSubscriptionChange(
                        kind = "downgrade",
                        targetTierId = "tier_starter",
                        targetTierName = "Starter",
                        effectiveAt = "2027-03-01",
                    ),
            )
        controller.openResumeDialog(downgradeSub)
        val downgradeImpact = resumeSubscriptionImpact(controller.resumeConfirmDialog!!)
        assertTrue(downgradeImpact.contains("Pro"))
        assertTrue(downgradeImpact.contains("Starter"))
        assertTrue(downgradeImpact.contains("继续按当前方案自动续费"))
        assertEquals(0, actions.resumeCalls)
    }

    @Test
    fun resumeConfirmationRejectsStaleTargetWithZeroWrite() =
        runTest {
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            val proTier = SubscriptionTierOption(id = "tier_pro", name = "Pro", priceDisplay = "$20/月", isCurrent = true)
            val original =
                SubscriptionStateSnapshot(
                    ok = true,
                    currentTierId = "tier_pro",
                    currentTierName = "Pro",
                    tiers = listOf(proTier),
                    pendingChange = PendingSubscriptionChange(kind = "cancellation", effectiveAt = "2027-02-01"),
                )
            val changed =
                original.copy(
                    pendingChange =
                        PendingSubscriptionChange(
                            kind = "downgrade",
                            targetTierId = "tier_starter",
                            targetTierName = "Starter",
                            effectiveAt = "2027-02-01",
                        ),
                )

            controller.openResumeDialog(original)
            controller.confirmResumeSubscription(changed)
            assertEquals(0, actions.resumeCalls)
            assertNull(controller.resumeConfirmDialog)
            assertEquals("stale_target", controller.localBoundError?.error?.code)

            controller.openResumeDialog(original)
            controller.confirmResumeSubscription(original)
            assertEquals(1, actions.resumeCalls)
            assertNull(controller.resumeConfirmDialog)
        }

    @Test
    fun resumeTargetBlockedWhenCannotChangePlanOrTeamContext() {
        val base =
            SubscriptionStateSnapshot(
                ok = true,
                currentTierId = "tier_pro",
                currentTierName = "Pro",
                pendingChange = PendingSubscriptionChange(kind = "cancellation"),
            )
        assertNotNull(buildResumeSubscriptionTarget(base))
        assertNull(buildResumeSubscriptionTarget(base.copy(canChangePlan = false)))
        assertNull(buildResumeSubscriptionTarget(base.copy(context = "team")))
        assertNull(buildResumeSubscriptionTarget(base.copy(ok = false)))
        assertNull(buildResumeSubscriptionTarget(base.copy(pendingChange = null)))
    }

    @Test
    fun nousAccountIdentityNeverFallsBackToServerUserId() =
        runTest {
            val uiState =
                AccountPlanUiState(
                    overview = AccountPlanOverview(portal = PortalAccountStatus(supported = true, loggedIn = false)),
                    accountDisplayName = null,
                    serverUserId = "local-admin",
                    serverLabel = "本机",
                )
            assertFalse(uiState.overview.isNousLoggedIn)
            assertNull(uiState.accountDisplayName)
            assertEquals("local-admin", uiState.serverUserId)

            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.signInNous()
            controller.reconnectNous()
            assertEquals(1, actions.signInCalls)
            assertEquals(1, actions.reconnectCalls)
            assertEquals(0, actions.signOutCalls)
        }

    @Test
    fun pendingChargeBlocksFreshKeyResubmitChecksByChargeIdAndAllowsIndependentAmount() =
        runTest {
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { amount, key ->
                val cid = if (amount == 25.0) "chg_101" else "chg_202"
                Result.success(BillingChargeResult(ok = true, chargeId = cid, idempotencyKey = key))
            }
            actions.pollResult = { id ->
                Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending"))
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
            val dk = defaultSubject.storageKey()

            controller.executeTopUp(25.0)
            assertEquals(listOf(25.0 to "key-1"), actions.topUpCalls)
            assertEquals(listOf("chg_101"), actions.pollCalls)
            assertEquals("chg_101", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = dk))

            controller.refresh()
            assertEquals("chg_101", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = dk))
            assertTrue(controller.idempotency.hasPendingVerification)

            controller.executeTopUp(25.0)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(listOf("chg_101", "chg_101"), actions.pollCalls)

            controller.executeTopUp(50.0)
            assertEquals(listOf(25.0 to "key-1", 50.0 to "key-2"), actions.topUpCalls)
            assertEquals("chg_101", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = dk))

            actions.pollResult = { id ->
                Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "settled"))
            }
            controller.pollCharge("chg_101")
            assertNull(controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = dk))
            assertEquals(2, actions.refreshCalls)

            controller.executeTopUp(25.0)
            assertEquals(listOf(25.0 to "key-1", 50.0 to "key-2", 25.0 to "key-3"), actions.topUpCalls)
        }

    @Test
    fun midPollTransportFailureBindsVerifyReconcileToPollChargeNotOverviewRefresh() =
        runTest {
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_202", idempotencyKey = key))
            }
            actions.pollResult = { Result.failure(IOException("poll dropped")) }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()

            controller.executeTopUp(25.0)
            val banner = controller.localBoundError
            assertNotNull(banner)
            assertEquals(
                BoundRetryAction.VerifyReconcile(
                    AccountPlanOperation.TopUp(25.0, "key-1", defaultSubject),
                    AccountPlanOperation.PollCharge("chg_202"),
                ),
                banner!!.retryAction,
            )
            assertEquals("查询充值状态", retryButtonLabel(banner))

            controller.retry(banner)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(0, actions.refreshCalls)
            assertEquals(listOf("chg_202", "chg_202"), actions.pollCalls)
        }

    @Test
    fun failedChargeClearsKeyForFreshRetryAndSurfacesLocalizedReason() =
        runTest {
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_fail", idempotencyKey = key))
            }
            actions.pollResult = { id ->
                Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "failed", reason = "card_declined"))
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()

            controller.executeTopUp(25.0)
            assertNull(controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = defaultSubject.storageKey()))
            assertEquals(
                BillingRecovery.PORTAL,
                controller.localBoundError
                    ?.error
                    ?.policy
                    ?.recovery,
            )
            assertTrue(
                controller.localBoundError
                    ?.error
                    ?.message
                    ?.contains("拒付") == true,
            )

            actions.pollResult = { id ->
                Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending"))
            }
            controller.executeTopUp(25.0)
            assertEquals(listOf(25.0 to "key-1", 25.0 to "key-2"), actions.topUpCalls)
        }

    @Test
    fun upgradeReceiptDistinguishesCompletedAlreadyOnTierRequiresActionPaymentFailedAndUnconfirmed() =
        runTest {
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
            val dk = defaultSubject.storageKey()

            actions.upgradeResult = { _, key ->
                Result.success(SubscriptionUpgradeResult(ok = true, status = "upgraded", targetTierName = "Max", idempotencyKey = key))
            }
            controller.executeUpgrade("tier_max")
            assertEquals(SubscriptionUpgradeOutcomeKind.COMPLETED, controller.activeUpgradeReceipt?.outcome)
            assertEquals(false, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)
            controller.reconcileObservedSubscription(defaultSub.copy(currentTierId = "tier_max"), defaultSubject)
            assertEquals(true, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)

            actions.upgradeResult = { _, key ->
                Result.success(
                    SubscriptionUpgradeResult(
                        ok = true,
                        status = "already_on_tier",
                        targetTierName = "Max",
                        idempotencyKey = key,
                    ),
                )
            }
            controller.executeUpgrade("tier_max")
            assertEquals(SubscriptionUpgradeOutcomeKind.ALREADY_ON_TIER, controller.activeUpgradeReceipt?.outcome)
            assertEquals(true, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)

            actions.upgradeResult = { _, key ->
                Result.success(
                    SubscriptionUpgradeResult(
                        ok = true,
                        status = "requires_action",
                        recoveryUrl = "https://portal.nousresearch.com/billing/sca/1",
                        idempotencyKey = key,
                    ),
                )
            }
            controller.executeUpgrade("tier_ultra")
            assertEquals(SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION, controller.activeUpgradeReceipt?.outcome)
            assertEquals(0, actions.openPortalCalls)
            assertTrue(controller.idempotency.hasPendingVerification)

            actions.upgradeResult = { _, key ->
                Result.success(
                    SubscriptionUpgradeResult(
                        ok = true,
                        status = "upgraded",
                        reason = "authentication_required",
                        recoveryUrl = "https://portal.nousresearch.com/billing/sca/2",
                        idempotencyKey = key,
                    ),
                )
            }
            controller.executeUpgrade("tier_auth")
            assertEquals(SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION, controller.activeUpgradeReceipt?.outcome)
            assertEquals(0, actions.openPortalCalls)

            actions.upgradeResult = { _, key ->
                Result.success(
                    SubscriptionUpgradeResult(
                        ok = true,
                        status = "payment_failed",
                        reason = "card_declined",
                        idempotencyKey = key,
                    ),
                )
            }
            controller.executeUpgrade("tier_declined")
            assertEquals(SubscriptionUpgradeOutcomeKind.PAYMENT_FAILED, controller.activeUpgradeReceipt?.outcome)
            assertNull(controller.idempotency.pendingVerificationKeyFor("upgrade", "tier_declined", subjectKey = dk))

            actions.upgradeResult = { _, key ->
                Result.success(SubscriptionUpgradeResult(ok = true, status = null, idempotencyKey = key))
            }
            controller.executeUpgrade("tier_unknown")
            assertEquals(SubscriptionUpgradeOutcomeKind.UNCONFIRMED, controller.activeUpgradeReceipt?.outcome)
            assertEquals("key-6", controller.idempotency.pendingVerificationKeyFor("upgrade", "tier_unknown", subjectKey = dk))
            assertTrue(controller.localBoundError?.retryAction is BoundRetryAction.VerifyReconcile)
        }

    @Test
    fun retryAfterEnforcedByMonotonicClockAndSameKeyRetryWorksAfterWait() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            var now = 1_000L
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        idempotencyKey = "key-1",
                        error = BillingEnvelopeError("rate_limited", "Too fast", retryAfterSeconds = 30.0),
                    ),
                )
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator(), clockMs = { now })
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A"),
                subjectA,
            )

            controller.executeTopUp(25.0)
            val banner = controller.localBoundError
            assertNotNull(banner)
            assertEquals(31_000L, banner!!.retryAtElapsedMs)
            assertTrue(banner.isSafeIdempotentWriteRetry)

            now = 15_000L
            controller.retry(banner)
            assertEquals(1, actions.topUpCalls.size)

            now = 31_000L
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_after_wait", idempotencyKey = key))
            }
            controller.retry(banner)
            assertEquals(listOf(25.0 to "key-1", 25.0 to "key-1"), actions.topUpCalls)
            assertEquals(listOf("chg_after_wait"), actions.pollCalls)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stepUpDisplaysVerificationEventWhileInFlightOpensWithoutCancellingAndClearsOnGrantDenyCancelOrTimeout() =
        runTest {
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())

            val grantDeferred = CompletableDeferred<Result<BillingStepUpResult>>()
            var capturedCallback: ((BillingStepUpVerification) -> Unit)? = null
            actions.stepUpHandler = { onVerification ->
                capturedCallback = onVerification
                grantDeferred.await()
            }
            val job1 = launch { controller.requestStepUp() }
            runCurrent()
            assertTrue(controller.stepUpInProgress)
            assertNull(controller.activeStepUpVerification)

            val verification = BillingStepUpVerification("https://portal.nousresearch.com/device?c=1", "WXYZ-1234")
            capturedCallback?.invoke(verification)
            assertEquals(verification, controller.activeStepUpVerification)
            assertEquals("BillingStepUpVerification(redacted)", controller.activeStepUpVerification.toString())

            controller.openStepUpVerificationUrl()
            assertEquals(listOf("https://portal.nousresearch.com/device?c=1"), actions.openPortalUrls)
            assertTrue(controller.stepUpInProgress)
            assertEquals(0, actions.refreshCalls)

            grantDeferred.complete(Result.success(BillingStepUpResult(ok = true, granted = true)))
            job1.join()
            assertFalse(controller.stepUpInProgress)
            assertNull(controller.activeStepUpVerification)
            assertEquals(1, actions.refreshCalls)

            actions.stepUpHandler = { Result.success(BillingStepUpResult(ok = true, granted = false)) }
            controller.requestStepUp()
            assertFalse(controller.stepUpInProgress)
            assertNull(controller.activeStepUpVerification)
            assertEquals("insufficient_scope", controller.localBoundError?.error?.code)

            val cancelDeferred = CompletableDeferred<Result<BillingStepUpResult>>()
            var lateCallback: ((BillingStepUpVerification) -> Unit)? = null
            actions.stepUpHandler = { onVerification ->
                lateCallback = onVerification
                cancelDeferred.await()
            }
            controller.launchStepUp(this)
            runCurrent()
            assertTrue(controller.stepUpInProgress)
            controller.cancelStepUp()
            assertFalse(controller.stepUpInProgress)
            assertNull(controller.activeStepUpVerification)
            lateCallback?.invoke(verification)
            assertNull(controller.activeStepUpVerification)
            cancelDeferred.cancel()
            runCurrent()

            actions.stepUpHandler = { Result.failure(IOException("step up timeout")) }
            controller.requestStepUp()
            assertFalse(controller.stepUpInProgress)
            assertNull(controller.activeStepUpVerification)
            assertNotNull(controller.localBoundError)
        }

    @Test
    fun linkPaymentMethodNeverMisclassifiedAsNoPaymentMethodOrDefaultChargeable() {
        val linkPm =
            BillingPaymentMethodSummary(
                hasPaymentMethod = true,
                brand = "Link",
                kind = BillingPaymentMethodKind.LINK,
                email = "ada@example.com",
            )
        val label = formatPaymentMethodLabel(linkPm)
        assertTrue(label.contains("Link · ada@example.com"))
        assertFalse(label.contains("尚未绑定"))

        val unknownCap = resolveBillingChargeCapability(BillingStateSnapshot(ok = true, paymentMethod = linkPm))
        assertFalse(unknownCap.canChargeInApp)

        val deniedCap = resolveBillingChargeCapability(BillingStateSnapshot(ok = true, paymentMethod = linkPm, canCharge = false))
        assertFalse(deniedCap.canChargeInApp)

        val allowedCap =
            resolveBillingChargeCapability(
                BillingStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    freeTierAccount = false,
                    canCharge = true,
                    paymentMethod = linkPm,
                ),
            )
        assertTrue(allowedCap.canChargeInApp)

        val freeCap =
            resolveBillingChargeCapability(
                BillingStateSnapshot(ok = true, loggedIn = true, freeTierAccount = true, canCharge = true, paymentMethod = linkPm),
            )
        assertFalse(freeCap.canChargeInApp)

        val loggedOutCap =
            resolveBillingChargeCapability(
                BillingStateSnapshot(ok = true, loggedIn = false, canCharge = true, paymentMethod = linkPm),
            )
        assertFalse(loggedOutCap.canChargeInApp)

        val roleDeniedCap =
            resolveBillingChargeCapability(
                BillingStateSnapshot(ok = true, loggedIn = true, canChangePlan = false, cliBillingEnabled = true, paymentMethod = linkPm),
            )
        assertFalse(roleDeniedCap.canChargeInApp)
        assertTrue(roleDeniedCap.reason?.contains("角色") == true)

        val cliOffCap =
            resolveBillingChargeCapability(
                BillingStateSnapshot(ok = true, loggedIn = true, canChangePlan = true, cliBillingEnabled = false, paymentMethod = linkPm),
            )
        assertFalse(cliOffCap.canChargeInApp)
        assertTrue(cliOffCap.reason?.contains("远程扣费") == true)

        assertTrue(formatPaymentMethodLabel(null).contains("Nous Portal"))
        assertFalse(formatPaymentMethodLabel(null).contains("尚未绑定"))
    }

    @Test
    fun selectablePresetsAndAmountValidationEnforceServerBoundsAndCentPrecision() {
        val serverBilling =
            BillingStateSnapshot(
                ok = true,
                chargePresetsUsd = listOf(100.0, 250.0),
                chargePresetsDisplay = listOf("$100", "$250"),
                minChargeUsd = 10.0,
                maxChargeUsd = 500.0,
            )
        assertEquals(
            listOf(ChargeAmountPreset(100.0, "$100"), ChargeAmountPreset(250.0, "$250")),
            resolveSelectableChargePresets(serverBilling),
        )
        assertNull(validateTopUpAmount("9.99", 10.0, 500.0).validAmountUsd)
        assertNull(validateTopUpAmount("500.01", 10.0, 500.0).validAmountUsd)
        assertNull(validateTopUpAmount("10.005", 10.0, 500.0).validAmountUsd)
        assertNull(validateTopUpAmount("0", 10.0, 500.0).validAmountUsd)
        assertNull(validateTopUpAmount("-5", 10.0, 500.0).validAmountUsd)
        assertNull(validateTopUpAmount("abc", 10.0, 500.0).validAmountUsd)
        assertEquals(10.0, validateTopUpAmount("10", 10.0, 500.0).validAmountUsd ?: 0.0, 0.0001)
        assertEquals(25.5, validateTopUpAmount("25.50", 10.0, 500.0).validAmountUsd ?: 0.0, 0.0001)
        assertEquals(100.0, validateTopUpAmount("\$100", 10.0, 500.0).validAmountUsd ?: 0.0, 0.0001)

        val fallbackFiltered =
            resolveSelectableChargePresets(
                BillingStateSnapshot(ok = true, minChargeUsd = 30.0, maxChargeUsd = 80.0),
            )
        assertEquals(listOf(50.0), fallbackFiltered.map { it.amountUsd })
    }

    @Test
    fun openPortalPropagatesLaunchFailureAndTriggersSingleReadOnlyVerifyOnlyOnReturnToSameSubject() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-1", "Org A")
            val subjectB = BillingSubjectIdentity("https://b.example", "user-2", "org-2", "Org B")
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())

            actions.openPortalResult = { Result.failure(IOException("no browser activity")) }
            val failed = controller.openPortal("https://portal.nousresearch.com/billing", subject = subjectA)
            assertFalse(failed)
            assertEquals(0, actions.refreshCalls)
            assertNull(controller.portalReturn.currentTarget)
            assertNotNull(controller.localBoundError)
            assertEquals(AccountPlanOperation.OpenPortal("https://portal.nousresearch.com/billing"), controller.localBoundError?.operation)

            actions.openPortalResult = { Result.success(Unit) }
            val opened = controller.openPortal("https://portal.nousresearch.com/billing", subject = subjectA)
            assertTrue(opened)
            assertEquals(0, actions.refreshCalls)
            assertEquals(subjectA, controller.portalReturn.currentTarget?.subject)

            // Resume without leaving app must NOT trigger verification.
            controller.verifyOnReturnToSameSubject(subjectA)
            assertEquals(0, actions.refreshCalls)

            // Leaving app and returning to a different subject B clears arming with zero refresh.
            controller.onLifecyclePause()
            controller.verifyOnReturnToSameSubject(subjectB)
            assertEquals(0, actions.refreshCalls)
            assertNull(controller.portalReturn.currentTarget)

            // Leaving app and returning to same subject A runs ONE merged read-only refresh.
            assertTrue(controller.openPortal("https://portal.nousresearch.com/billing", subject = subjectA))
            controller.onLifecyclePause()
            controller.verifyOnReturnToSameSubject(subjectA)
            assertEquals(1, actions.refreshCalls)
            controller.verifyOnReturnToSameSubject(subjectA)
            assertEquals(1, actions.refreshCalls)

            // Charge-bound portal trip verifies via single pollCharge on return without clearing unconfirmed key.
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_ret", idempotencyKey = key))
            }
            actions.pollResult = { id ->
                Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending"))
            }
            controller.executeTopUp(25.0)
            assertEquals(listOf("chg_ret"), actions.pollCalls)
            assertTrue(controller.openPortal("https://portal.nousresearch.com/billing", subject = subjectA, chargeId = "chg_ret"))
            controller.onLifecyclePause()
            controller.verifyOnReturnToSameSubject(subjectA)
            assertEquals(listOf("chg_ret", "chg_ret"), actions.pollCalls)
            assertEquals(1, actions.refreshCalls)
            assertEquals("chg_ret", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = subjectA.storageKey()))
        }

    @Test
    fun resumeVerificationRequiresSameSubjectLoggedInClearedCancelAndClearedDowngrade() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-1", "Org A")
            val subjectB = BillingSubjectIdentity("https://b.example", "user-2", "org-2", "Org B")
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            val downgradeSub =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-1",
                    orgName = "Org A",
                    currentTierId = "tier_pro",
                    currentTierName = "Pro",
                    cancelAtPeriodEnd = false,
                    hasPendingDowngrade = true,
                    pendingChange =
                        PendingSubscriptionChange(
                            kind = "downgrade",
                            targetTierId = "tier_starter",
                            targetTierName = "Starter",
                        ),
                )

            controller.openResumeDialog(downgradeSub, subjectA)
            controller.confirmResumeSubscription(downgradeSub, subjectA)
            assertEquals(1, actions.resumeCalls)
            assertEquals(ResumeVerificationOutcome.UNCONFIRMED, controller.resumeVerificationOutcome)
            assertFalse(controller.activeResumeVerification?.confirmed == true)

            // Same tier with cancel_at_period_end == true MUST NOT verify as completed.
            controller.reconcileObservedSubscription(
                downgradeSub.copy(cancelAtPeriodEnd = true, hasPendingDowngrade = false, pendingChange = null),
                subjectA,
            )
            assertEquals(ResumeVerificationOutcome.STILL_PENDING, controller.resumeVerificationOutcome)
            assertFalse(controller.activeResumeVerification?.confirmed == true)

            // Same tier with pending downgrade still present MUST NOT verify as completed.
            controller.reconcileObservedSubscription(downgradeSub, subjectA)
            assertEquals(ResumeVerificationOutcome.STILL_PENDING, controller.resumeVerificationOutcome)
            assertFalse(controller.activeResumeVerification?.confirmed == true)

            // loggedIn == false or missing cancelAtPeriodEnd MUST stay UNCONFIRMED.
            controller.reconcileObservedSubscription(
                downgradeSub.copy(loggedIn = false, cancelAtPeriodEnd = false, hasPendingDowngrade = false, pendingChange = null),
                subjectA,
            )
            assertEquals(ResumeVerificationOutcome.UNCONFIRMED, controller.resumeVerificationOutcome)
            controller.reconcileObservedSubscription(
                downgradeSub.copy(loggedIn = true, cancelAtPeriodEnd = null, hasPendingDowngrade = false, pendingChange = null),
                subjectA,
            )
            assertEquals(ResumeVerificationOutcome.UNCONFIRMED, controller.resumeVerificationOutcome)

            // Switching B -> A is strictly read-only and does NOT overwrite or confirm pending verification.
            controller.reconcileObservedSubscription(
                downgradeSub.copy(
                    orgId = "org-2",
                    orgName = "Org B",
                    cancelAtPeriodEnd = false,
                    hasPendingDowngrade = false,
                    pendingChange = null,
                ),
                subjectB,
            )
            assertEquals(ResumeVerificationOutcome.SUBJECT_MISMATCH, controller.resumeVerificationOutcome)
            assertFalse(controller.activeResumeVerification?.confirmed == true)

            // Only exact same instance/account/org/tier, loggedIn == true, cancelAtPeriodEnd == false, downgrade cleared confirms.
            controller.reconcileObservedSubscription(
                downgradeSub.copy(
                    loggedIn = true,
                    cancelAtPeriodEnd = false,
                    hasPendingDowngrade = false,
                    pendingChange = null,
                ),
                subjectA,
            )
            assertEquals(ResumeVerificationOutcome.CONFIRMED, controller.resumeVerificationOutcome)
            assertTrue(controller.activeResumeVerification?.confirmed == true)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stepUpRemainsActiveLongerThan45sAcceptsLateEventAndPropagatesBrowserLaunchFailure() =
        runTest {
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            val deferred = CompletableDeferred<Result<BillingStepUpResult>>()
            var captured: ((BillingStepUpVerification) -> Unit)? = null
            actions.stepUpHandler = { onVerification ->
                captured = onVerification
                deferred.await()
            }

            val job = launch { controller.requestStepUp() }
            runCurrent()
            advanceTimeBy(90_000L)
            runCurrent()
            assertTrue(controller.stepUpInProgress)

            val verification = BillingStepUpVerification("https://portal.nousresearch.com/device?c=90S", "LONG-WAIT")
            captured?.invoke(verification)
            assertEquals(verification, controller.activeStepUpVerification)

            actions.openPortalResult = { Result.failure(IOException("browser blocked")) }
            val openResult = controller.openStepUpVerificationUrl()
            assertTrue(openResult.isFailure)
            assertTrue(controller.stepUpInProgress)
            assertEquals(verification, controller.activeStepUpVerification)
            assertNotNull(controller.localBoundError)

            advanceTimeBy(90_000L)
            deferred.complete(Result.success(BillingStepUpResult(ok = true, granted = true)))
            job.join()
            assertFalse(controller.stepUpInProgress)
            assertNull(controller.activeStepUpVerification)
            assertEquals(1, actions.refreshCalls)
            assertNull(controller.localBoundError)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun auditPolishVerifiesPendingChargeFilterStepUpCancelErrorClearAndRetryAfterClamp() =
        runTest {
            assertEquals(
                "chg_live",
                pendingPortalChargeId(BillingChargeStatusResult(ok = true, chargeId = "chg_live", status = "pending")),
            )
            assertNull(pendingPortalChargeId(BillingChargeStatusResult(ok = true, chargeId = "chg_done", status = "settled")))
            assertNull(pendingPortalChargeId(BillingChargeStatusResult(ok = true, chargeId = "chg_fail", status = "failed")))
            assertNull(pendingPortalChargeId(null))

            val hugeError = BillingEnvelopeError("rate_limited", "wait", retryAfterSeconds = 1_000_000.0)
            assertEquals(86_401_000L, computeRetryAtElapsedMs(hugeError, 1_000L))

            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            val deferred = CompletableDeferred<Result<BillingStepUpResult>>()
            var captured: ((BillingStepUpVerification) -> Unit)? = null
            actions.stepUpHandler = { onVerification ->
                captured = onVerification
                deferred.await()
            }
            actions.openPortalResult = { Result.failure(IOException("no browser")) }

            controller.launchStepUp(this)
            runCurrent()
            captured?.invoke(BillingStepUpVerification("https://portal.nousresearch.com/device?c=X", "CODE-X"))
            assertTrue(controller.openStepUpVerificationUrl().isFailure)
            assertNotNull(controller.localBoundError)

            controller.cancelStepUp()
            assertNull(controller.localBoundError)
            assertFalse(controller.stepUpInProgress)
            deferred.cancel()
            runCurrent()
        }

    @Test
    fun upgradeReceiptRefusesCrossOrgSameTierConfirmationAfterPortalReturn() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val actions = FakeAccountPlanActions()
            actions.upgradeResult = { _, key ->
                Result.success(
                    SubscriptionUpgradeResult(
                        ok = true,
                        status = "requires_action",
                        recoveryUrl = "https://portal.nousresearch.com/billing/sca/a",
                        idempotencyKey = key,
                    ),
                )
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
            controller.executeUpgrade("tier_max", subject = subjectA)
            assertEquals(subjectA, controller.activeUpgradeReceipt?.subject)
            assertEquals(false, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)
            assertEquals(
                "key-1",
                controller.idempotency.pendingVerificationKeyFor("upgrade", "tier_max", subjectKey = subjectA.storageKey()),
            )

            assertTrue(
                controller.openPortal(
                    "https://portal.nousresearch.com/billing/sca/a",
                    subject = subjectA,
                    tierId = "tier_max",
                ),
            )
            controller.onLifecyclePause()
            controller.verifyOnReturnToSameSubject(subjectA)
            assertEquals(1, actions.refreshCalls)

            // Org B returning the same tierId MUST NOT confirm A or clear A's pending key.
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B", currentTierId = "tier_max"),
                subjectB,
            )
            assertEquals(false, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)
            assertEquals(
                "key-1",
                controller.idempotency.pendingVerificationKeyFor("upgrade", "tier_max", subjectKey = subjectA.storageKey()),
            )

            // Even stale UI subject A paired with org B payload MUST NOT confirm or clear.
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B", currentTierId = "tier_max"),
                subjectA,
            )
            assertEquals(false, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)
            assertEquals(
                "key-1",
                controller.idempotency.pendingVerificationKeyFor("upgrade", "tier_max", subjectKey = subjectA.storageKey()),
            )

            // Exact org A loggedIn == true with same tierId confirms and clears.
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A", currentTierId = "tier_max"),
                subjectA,
            )
            assertEquals(true, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)
            assertNull(controller.idempotency.pendingVerificationKeyFor("upgrade", "tier_max", subjectKey = subjectA.storageKey()))
        }

    @Test
    fun resumeFromCancellationRejectsPendingDowngradeEvenWhenCancelAtPeriodEndIsFalse() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            val cancelSub =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-a",
                    orgName = "Org A",
                    currentTierId = "tier_pro",
                    currentTierName = "Pro",
                    cancelAtPeriodEnd = true,
                    pendingChange = PendingSubscriptionChange(kind = "cancellation"),
                )

            controller.openResumeDialog(cancelSub, subjectA)
            controller.confirmResumeSubscription(cancelSub, subjectA)
            assertEquals(ResumeVerificationOutcome.UNCONFIRMED, controller.resumeVerificationOutcome)

            // cancel_at_period_end is false, but a pending downgrade to Starter remains -> MUST NOT report confirmed!
            controller.reconcileObservedSubscription(
                cancelSub.copy(
                    cancelAtPeriodEnd = false,
                    hasPendingDowngrade = true,
                    pendingChange =
                        PendingSubscriptionChange(
                            kind = "downgrade",
                            targetTierId = "tier_starter",
                            targetTierName = "Starter",
                        ),
                ),
                subjectA,
            )
            assertEquals(ResumeVerificationOutcome.STILL_PENDING, controller.resumeVerificationOutcome)
            assertFalse(controller.activeResumeVerification?.confirmed == true)

            // Even if pendingChange was omitted while hasPendingDowngrade == true, stay STILL_PENDING.
            controller.reconcileObservedSubscription(
                cancelSub.copy(cancelAtPeriodEnd = false, hasPendingDowngrade = true, pendingChange = null),
                subjectA,
            )
            assertEquals(ResumeVerificationOutcome.STILL_PENDING, controller.resumeVerificationOutcome)
            assertFalse(controller.activeResumeVerification?.confirmed == true)

            // Only cleared cancel + no pending downgrade confirms.
            controller.reconcileObservedSubscription(
                cancelSub.copy(cancelAtPeriodEnd = false, hasPendingDowngrade = false, pendingChange = null),
                subjectA,
            )
            assertEquals(ResumeVerificationOutcome.CONFIRMED, controller.resumeVerificationOutcome)
            assertTrue(controller.activeResumeVerification?.confirmed == true)
        }

    @Test
    fun upgradeRetryPreservesOriginalSubjectAfterOrgSwitch() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val actions = FakeAccountPlanActions()
            actions.upgradeResult = { _, key ->
                Result.success(
                    SubscriptionUpgradeResult(
                        ok = false,
                        idempotencyKey = key,
                        error = BillingEnvelopeError("stripe_unavailable", "Temporary error"),
                    ),
                )
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
            controller.executeUpgrade("tier_max", subject = subjectA)

            val banner = controller.localBoundError
            assertNotNull(banner)
            val op = banner!!.operation as AccountPlanOperation.UpgradeTier
            assertEquals(subjectA, op.subject)

            // Switch lastObservedSubject to org B before retrying org A's upgrade -> ZERO writes (#1114)!
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B", currentTierId = "tier_pro"),
                subjectB,
            )
            actions.upgradeResult = { _, key ->
                Result.success(SubscriptionUpgradeResult(ok = true, status = "upgraded", targetTierName = "Max", idempotencyKey = key))
            }
            controller.retry(banner)
            assertEquals(listOf("tier_max" to "key-1"), actions.upgradeCalls)
            assertEquals("stale_target", controller.localBoundError?.error?.code)
            assertTrue(controller.localBoundError?.retryAction is BoundRetryAction.VerifyReconcile)

            // Switching back to org A allows explicit user-initiated retry with original key.
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A", currentTierId = "tier_pro"),
                subjectA,
            )
            controller.executeUpgrade("tier_max", pinnedKey = op.idempotencyKey, subject = subjectA)
            assertEquals(subjectA, controller.activeUpgradeReceipt?.subject)
            assertEquals(false, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)
            assertEquals(listOf("tier_max" to "key-1", "tier_max" to "key-1"), actions.upgradeCalls)

            // Org B returning the same tierId must NOT confirm org A's retried receipt.
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B", currentTierId = "tier_max"),
                subjectB,
            )
            assertEquals(false, controller.activeUpgradeReceipt?.confirmedBySubscriptionState)
        }

    @Test
    fun topUpNamespacesKeysBySubjectBlocksCrossOrgRetryInvalidatesDialogsAndPersistsMinimalPendingState() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val savedSnapshots = mutableListOf<String>()
            val coordinator = BillingIdempotencyCoordinator(keyGenerator = { "k-${savedSnapshots.size + 100}" }) { savedSnapshots.add(it) }
            val seq = sequentialCoordinator()
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, seq)

            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A", currentTierId = "tier_pro"),
                subjectA,
            )
            // Open confirm dialogs, then switch to org B -> all dialogs invalidated (#1114).
            controller.openTopUpDialog()
            controller.openAutoReloadDialog()
            controller.openResumeDialog(
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-a",
                    currentTierId = "tier_pro",
                    cancelAtPeriodEnd = true,
                ),
                subjectA,
            )
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B", currentTierId = "tier_pro"),
                subjectB,
            )
            assertFalse(controller.showTopUpDialog)
            assertFalse(controller.showAutoReloadDialog)
            assertNull(controller.resumeConfirmDialog)

            // Same $25.00 amount under A vs B uses distinct keys.
            val keyA = seq.keyFor("charge", "25.00", subjectKey = subjectA.storageKey())
            val keyB = seq.keyFor("charge", "25.00", subjectKey = subjectB.storageKey())
            assertNotEquals(keyA, keyB)

            // #1115②: network_error and endpoint_unavailable stay AMBIGUOUS_UNCONFIRMED (VerifyReconcile, never SafeRetry).
            actions.topUpResult = { _, key ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        idempotencyKey = key,
                        error = BillingEnvelopeError("network_error", "timeout"),
                    ),
                )
            }
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A", currentTierId = "tier_pro"),
                subjectA,
            )
            controller.executeTopUp(25.0, subject = subjectA)
            assertTrue(controller.localBoundError?.retryAction is BoundRetryAction.VerifyReconcile)
            assertEquals(true, controller.localBoundError?.requiresVerification)

            actions.topUpResult = { _, key ->
                Result.success(
                    BillingChargeResult(
                        ok = false,
                        idempotencyKey = key,
                        error = BillingEnvelopeError("endpoint_unavailable", "bad json"),
                    ),
                )
            }
            controller.executeTopUp(50.0, subject = subjectA)
            assertTrue(controller.localBoundError?.retryAction is BoundRetryAction.VerifyReconcile)

            // Persisted pending charge survives recreation without minting a fresh key or leaking secrets.
            val persistCoord =
                BillingIdempotencyCoordinator(
                    keyGenerator = { "fresh-key" },
                    onChanged = { savedSnapshots.add(it) },
                )
            persistCoord.recordChargeAccepted("charge", "25.00", "chg_persist_1", "orig-key", subjectKey = subjectA.storageKey())
            val encoded = savedSnapshots.last()
            assertFalse(encoded.contains("verification_url"))
            assertFalse(encoded.contains("user_code"))
            val restored = BillingIdempotencyCoordinator(keyGenerator = { "should-not-mint" })
            restored.restorePendingSnapshot(encoded)
            assertEquals("chg_persist_1", restored.pendingChargeIdFor("charge", "25.00", subjectKey = subjectA.storageKey()))
            assertNull(restored.pendingChargeIdFor("charge", "25.00", subjectKey = subjectB.storageKey()))
            assertNotNull(coordinator)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun inFlightTopUpAndPollUnderOrgADoNotMutateOrgBWhenReturningLateAndOrgBRunsSameAmountIndependently() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val subB = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")
            val actions = FakeAccountPlanActions()
            val chargeADeferred = CompletableDeferred<Result<BillingChargeResult>>()
            val pollADeferred = CompletableDeferred<Result<BillingChargeStatusResult>>()
            actions.topUpResult = { _, key ->
                if (key == "key-1") {
                    chargeADeferred.await()
                } else {
                    Result.success(BillingChargeResult(ok = true, chargeId = "chg_b", idempotencyKey = key))
                }
            }
            actions.pollResult = { id ->
                if (id == "chg_a") {
                    pollADeferred.await()
                } else {
                    Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending"))
                }
            }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.reconcileObservedSubscription(subA, subjectA)

            // Start A's $25 top-up (suspended).
            val jobA = launch { controller.executeTopUp(25.0, subject = subjectA) }
            runCurrent()

            // Switch to B and confirm the exact same $25 amount independently.
            controller.reconcileObservedSubscription(subB, subjectB)
            assertFalse(controller.dialogSubmitting)
            controller.executeTopUp(25.0, subject = subjectB)
            assertEquals(listOf("chg_b"), actions.pollCalls)
            assertEquals("chg_b", controller.localChargeStatus?.chargeId)
            assertEquals(subjectB, controller.localChargeSubject)

            // A's top-up resolves late while B is active: recorded ONLY under A, never polls A, never alters B.
            chargeADeferred.complete(Result.success(BillingChargeResult(ok = true, chargeId = "chg_a", idempotencyKey = "key-1")))
            jobA.join()
            assertEquals(listOf("chg_b"), actions.pollCalls)
            assertEquals("chg_b", controller.localChargeStatus?.chargeId)
            assertEquals(subjectB, controller.localChargeSubject)
            assertNull(controller.localBoundError)
            assertEquals("chg_a", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = subjectA.storageKey()))
            assertEquals("chg_b", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = subjectB.storageKey()))

            // Switch back to A -> chg_a is directly visible & queryable without re-entering $25.
            controller.reconcileObservedSubscription(subA, subjectA)
            assertEquals("chg_a", controller.localChargeStatus?.chargeId)
            val pollJobA = launch { controller.pollCharge("chg_a", subjectA) }
            runCurrent()

            // Switch to B while A's poll is in flight; late settled A settles ONLY A and never touches B.
            controller.reconcileObservedSubscription(subB, subjectB)
            assertEquals("chg_b", controller.localChargeStatus?.chargeId)
            pollADeferred.complete(Result.success(BillingChargeStatusResult(ok = true, chargeId = "chg_a", status = "settled")))
            pollJobA.join()
            assertNull(controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = subjectA.storageKey()))
            assertEquals("chg_b", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = subjectB.storageKey()))
            assertEquals("chg_b", controller.localChargeStatus?.chargeId)
            assertEquals(subjectB, controller.localChargeSubject)
            assertEquals(0, actions.refreshCalls)
        }

    @Test
    fun reopenedControllerSurfacesPersistedPendingChargeForOriginalSubjectWithoutReenteringAmount() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val subB = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")
            var persisted = ""
            val writer = BillingIdempotencyCoordinator(keyGenerator = { "orig-a" }, onChanged = { persisted = it })
            writer.recordChargeAccepted("charge", "25.00", "chg_persist_a", "orig-a", subjectKey = subjectA.storageKey())

            val restored = BillingIdempotencyCoordinator(keyGenerator = { "unused" })
            restored.restorePendingSnapshot(persisted)
            val actions = FakeAccountPlanActions()
            actions.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending")) }
            val controller = AccountPlanOperationController(actions, restored)

            controller.reconcileObservedSubscription(subA, subjectA)
            assertEquals("chg_persist_a", controller.localChargeStatus?.chargeId)
            assertEquals(listOf("chg_persist_a"), controller.pendingChargesForSubject(subjectA).map { it.chargeId })
            controller.pollCharge("chg_persist_a", subjectA)
            assertEquals(0, actions.topUpCalls.size)
            assertEquals(listOf("chg_persist_a"), actions.pollCalls)

            controller.reconcileObservedSubscription(subB, subjectB)
            assertNull(controller.localChargeStatus)
            assertTrue(controller.pendingChargesForSubject(subjectB).isEmpty())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun latePreviewAndScheduleChangeFailClosedAcrossSubjectSwitchAndConfirmedReceiptHidesVerifyPrompt() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val subB = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")
            val actions = FakeAccountPlanActions()
            val previewADeferred = CompletableDeferred<Result<SubscriptionPreviewResult>>()
            actions.previewResult = { previewADeferred.await() }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())

            // Fail-closed when lastObservedSubject is null (#df33252c M2).
            controller.executeTopUp(25.0)
            controller.executeUpgrade("tier_max")
            controller.scheduleTierChange("tier_starter", cancel = false)
            assertTrue(actions.topUpCalls.isEmpty())
            assertTrue(actions.upgradeCalls.isEmpty())
            assertTrue(actions.scheduleCalls.isEmpty())
            assertEquals("stale_target", controller.localBoundError?.error?.code)

            // Late preview from A must be discarded after switching to B (#1123).
            controller.reconcileObservedSubscription(subA, subjectA)
            val previewJob = launch { controller.previewTier("tier_max", subjectA) }
            runCurrent()
            controller.reconcileObservedSubscription(subB, subjectB)
            previewADeferred.complete(
                Result.success(SubscriptionPreviewResult(ok = true, targetTierId = "tier_max", effect = "charge_now")),
            )
            previewJob.join()
            assertNull(controller.previewDialog)
            assertNull(controller.previewDialogSubject)

            // Downgrade/schedule bound to A must fail closed when B is active (#1123).
            controller.scheduleTierChange("tier_starter", cancel = false, subject = subjectA)
            assertTrue(actions.scheduleCalls.isEmpty())
            assertEquals("stale_target", controller.localBoundError?.error?.code)

            // Subject A must NOT see subject B's bound error banner (#df33252c M1).
            assertNull(controller.effectiveBoundError(AccountPlanUiState(), subjectA))
            assertNotNull(controller.effectiveBoundError(AccountPlanUiState(), subjectB))

            // #1121: confirmed upgrade receipt withdraws stale verification prompt and Portal button.
            val confirmedReceipt =
                SubscriptionUpgradeReceipt(
                    outcome = SubscriptionUpgradeOutcomeKind.REQUIRES_ACTION,
                    targetTierId = "tier_max",
                    targetTierName = "Max",
                    status = "requires_action",
                    reason = null,
                    message = "升级至 Max 需要完成验证，请前往 Portal 处理",
                    recoveryUrl = "https://portal.nousresearch.com/billing/sca/1",
                    confirmedBySubscriptionState = true,
                    subject = subjectA,
                )
            val (bodyText, showPortalBtn) = upgradeReceiptDisplayState(confirmedReceipt)
            assertEquals("已确认当前方案为 Max。", bodyText)
            assertFalse(showPortalBtn)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun abaVisitRaceDoesNotCloseNewDialogOrAutoPollOldChargeOnSecondVisitToA() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val subB = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")
            val actions = FakeAccountPlanActions()
            val topUpADeferred = CompletableDeferred<Result<BillingChargeResult>>()
            actions.topUpResult = { _, _ -> topUpADeferred.await() }
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())

            controller.reconcileObservedSubscription(subA, subjectA)
            val jobA1 = launch { controller.executeTopUp(25.0, subject = subjectA) }
            runCurrent()

            // Switch A -> B -> A while jobA1 is still in flight, then open a new top-up dialog.
            controller.reconcileObservedSubscription(subB, subjectB)
            controller.reconcileObservedSubscription(subA, subjectA)
            controller.openTopUpDialog()
            assertTrue(controller.showTopUpDialog)

            topUpADeferred.complete(Result.success(BillingChargeResult(ok = true, chargeId = "chg_a1", idempotencyKey = "key-1")))
            jobA1.join()
            // Recorded under A's idempotency store, yet MUST NOT close the new dialog or auto-poll.
            assertEquals("chg_a1", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = subjectA.storageKey()))
            assertTrue(controller.showTopUpDialog)
            assertTrue(actions.pollCalls.isEmpty())
        }
}
