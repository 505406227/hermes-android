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
        var refreshResult: suspend () -> Result<Unit> = { Result.success(Unit) }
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
        var autoReloadResult: suspend (Boolean, Double?, Double?) -> Result<BillingMutationResult> = { _, _, _ ->
            Result.success(BillingMutationResult(ok = true))
        }
        var resumeResult: suspend () -> Result<BillingMutationResult> = {
            Result.success(BillingMutationResult(ok = true))
        }
        var keepGoingResult: suspend (Boolean) -> Result<BillingMutationResult> = {
            Result.success(BillingMutationResult(ok = true))
        }
        var freeTierResult: suspend () -> Result<FreeTierStatusSnapshot> = {
            Result.success(FreeTierStatusSnapshot(supported = true, active = true))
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
            return resumeResult()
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
            return keepGoingResult(enabled)
        }

        override suspend fun requestStepUp(onVerification: (BillingStepUpVerification) -> Unit): Result<BillingStepUpResult> {
            stepUpCalls++
            return stepUpHandler(onVerification)
        }

        override suspend fun provisionOrClaimFreeTier(): Result<FreeTierStatusSnapshot> {
            freeTierCalls++
            return freeTierResult()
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
            var topUpSeq = 0
            actions.topUpResult = { amount, key ->
                val cid =
                    when {
                        amount == 25.0 && ++topUpSeq == 1 -> "chg_101"
                        amount == 25.0 -> "chg_303"
                        else -> "chg_202"
                    }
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

            // Second $25.00 top-up receives distinct chg_303 and becomes visibly pending in UI state.
            actions.pollResult = { id ->
                Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending"))
            }
            controller.executeTopUp(25.0)
            assertEquals(listOf(25.0 to "key-1", 50.0 to "key-2", 25.0 to "key-3"), actions.topUpCalls)
            assertEquals("chg_303", controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = dk))
            assertEquals("chg_303", controller.localChargeStatus?.chargeId)
            assertEquals("pending", controller.localChargeStatus?.status)
            assertEquals(listOf("chg_101", "chg_101", "chg_202", "chg_101", "chg_303"), actions.pollCalls)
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
            var topUpSeq = 0
            actions.topUpResult = { _, key ->
                val cid = if (++topUpSeq == 1) "chg_fail" else "chg_retry_2"
                Result.success(BillingChargeResult(ok = true, chargeId = cid, idempotencyKey = key))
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
            assertEquals(
                "chg_retry_2",
                controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = defaultSubject.storageKey()),
            )
            assertEquals("chg_retry_2", controller.localChargeStatus?.chargeId)
            assertEquals("pending", controller.localChargeStatus?.status)
            assertNull(controller.localBoundError)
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
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-1", orgName = "Org A"),
                subjectA,
            )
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationMidTopUpAndMidUpgradePersistsUnconfirmedWriteForExplicitVerificationWithoutFreshKeyOrAutoResend() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            var persisted = ""
            var seq = 0
            val writer =
                BillingIdempotencyCoordinator(
                    keyGenerator = { "key-${++seq}" },
                    onChanged = { persisted = it },
                )
            val topUpStarted = CompletableDeferred<Unit>()
            val upgradeStarted = CompletableDeferred<Unit>()
            val actions = FakeAccountPlanActions()
            actions.topUpResult = { _, _ ->
                topUpStarted.complete(Unit)
                CompletableDeferred<Result<BillingChargeResult>>().await()
            }
            actions.upgradeResult = { _, _ ->
                upgradeStarted.complete(Unit)
                CompletableDeferred<Result<SubscriptionUpgradeResult>>().await()
            }
            val controller = AccountPlanOperationController(actions, writer)
            controller.reconcileObservedSubscription(subA, subjectA)

            val topUpJob = launch { controller.executeTopUp(25.0, subject = subjectA) }
            topUpStarted.await()
            topUpJob.cancel()
            runCurrent()
            assertTrue(persisted.contains("IN_FLIGHT_UNCONFIRMED"))
            assertTrue(persisted.contains("key-1"))
            assertFalse(persisted.contains("verification_url"))
            assertFalse(persisted.contains("user_code"))

            val upgradeJob = launch { controller.executeUpgrade("tier_max", subject = subjectA) }
            upgradeStarted.await()
            upgradeJob.cancel()
            runCurrent()
            assertTrue(persisted.contains("tier_max"))
            assertTrue(persisted.contains("key-2"))

            // Recreate coordinator + controller from persisted snapshot: zero auto-resend, same keys preserved.
            val restored = BillingIdempotencyCoordinator(keyGenerator = { "fresh-should-not-mint" })
            restored.restorePendingSnapshot(persisted)
            val newActions = FakeAccountPlanActions()
            val reopened = AccountPlanOperationController(newActions, restored)
            reopened.reconcileObservedSubscription(subA, subjectA)

            assertTrue(newActions.topUpCalls.isEmpty())
            assertTrue(newActions.upgradeCalls.isEmpty())
            val pendingA = reopened.pendingUnconfirmedWritesForSubject(subjectA)
            assertEquals(listOf("charge", "upgrade"), pendingA.map { it.action })
            assertEquals(listOf("key-1", "key-2"), pendingA.map { it.key })
            assertTrue(reopened.pendingUnconfirmedWritesForSubject(subjectB).isEmpty())
            assertEquals("key-1", restored.keyFor("charge", "25.00", subjectKey = subjectA.storageKey()))
            assertEquals("key-2", restored.keyFor("upgrade", "tier_max", subjectKey = subjectA.storageKey()))

            // Cross-org same tierId must NOT clear A's persisted upgrade; matching org A clears only the upgrade.
            reopened.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B", currentTierId = "tier_max"),
                subjectB,
            )
            assertEquals(2, reopened.pendingUnconfirmedWritesForSubject(subjectA).size)
            reopened.reconcileObservedSubscription(subA.copy(currentTierId = "tier_max"), subjectA)
            assertEquals(listOf("charge"), reopened.pendingUnconfirmedWritesForSubject(subjectA).map { it.action })
        }

    @Test
    fun orgDisplayNameRenamePreservesPendingOrdersAndBlankOrgSubjectsWithAccountOrBotKeysDoNotCollide() {
        val orgOld = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
        val orgRenamed = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A Renamed")
        assertEquals(orgOld.storageKey(), orgRenamed.storageKey())

        val actions = FakeAccountPlanActions()
        val controller = AccountPlanOperationController(actions, sequentialCoordinator())
        controller.reconcileObservedSubscription(
            SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A"),
            orgOld,
        )
        controller.idempotency.recordChargeAccepted("charge", "25.00", "chg_keep", "k-1", subjectKey = orgOld.storageKey())
        controller.openTopUpDialog()
        controller.reconcileObservedSubscription(
            SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A Renamed"),
            orgRenamed,
        )
        assertTrue(controller.showTopUpDialog)
        assertEquals(listOf("chg_keep"), controller.pendingChargesForSubject(orgRenamed).map { it.chargeId })

        val blankOrg1 = BillingSubjectIdentity("https://a.example", "user-1", null, "Team A")
        val blankOrg2 = BillingSubjectIdentity("https://a.example", "user-1", "  ", "Team B")
        assertNotEquals(blankOrg1.storageKey(), blankOrg2.storageKey())

        val acct1 = BillingSubjectIdentity(null, null, null, null, accountKey = "acct-1")
        val acct2 = BillingSubjectIdentity(null, null, null, null, accountKey = "acct-2")
        assertNotEquals(acct1.storageKey(), acct2.storageKey())

        val bot1 = BillingSubjectIdentity(null, null, null, null, botKey = "bot-1")
        val bot2 = BillingSubjectIdentity(null, null, null, null, botKey = "bot-2")
        assertNotEquals(bot1.storageKey(), bot2.storageKey())

        val stateRenamedOld =
            AccountPlanUiState(
                serverLabel = "https://a.example",
                serverUserId = "user-1",
                overview =
                    AccountPlanOverview(
                        subscription = SubscriptionStateSnapshot(ok = true, orgId = "org-a", orgName = "Old Name"),
                    ),
            )
        val stateRenamedNew =
            stateRenamedOld.copy(
                overview =
                    AccountPlanOverview(
                        subscription = SubscriptionStateSnapshot(ok = true, orgId = "org-a", orgName = "New Name"),
                    ),
            )
        assertEquals(
            stateRenamedOld.billingSubjectIdentity().storageKey(),
            stateRenamedNew.billingSubjectIdentity().storageKey(),
        )

        val emailA = AccountPlanUiState(accountEmail = "a@example.com").billingSubjectIdentity()
        val emailB = AccountPlanUiState(accountEmail = "b@example.com").billingSubjectIdentity()
        assertNotEquals(emailA.storageKey(), emailB.storageKey())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun subjectSwitchCancelsStepUpAndDropsLateResponsesForResumeAutoReloadKeepGoingAndFreeTier() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B")
            val subA =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-a",
                    orgName = "Org A",
                    currentTierId = "tier_pro",
                    pendingChange = PendingSubscriptionChange(kind = "cancellation"),
                )
            val subB =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-b",
                    orgName = "Org B",
                    currentTierId = "tier_pro",
                    pendingChange = PendingSubscriptionChange(kind = "cancellation"),
                )
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.reconcileObservedSubscription(subA, subjectA)

            // 1. Step-up: switching A -> B cancels A and drops A's late verification URL and grant.
            val stepUpADeferred = CompletableDeferred<Result<BillingStepUpResult>>()
            var stepUpACallback: ((BillingStepUpVerification) -> Unit)? = null
            var stepUpBCallback: ((BillingStepUpVerification) -> Unit)? = null
            val stepUpBDeferred = CompletableDeferred<Result<BillingStepUpResult>>()
            var stepSeq = 0
            actions.stepUpHandler = { cb ->
                if (++stepSeq == 1) {
                    stepUpACallback = cb
                    stepUpADeferred.await()
                } else {
                    stepUpBCallback = cb
                    stepUpBDeferred.await()
                }
            }
            controller.launchStepUp(this)
            runCurrent()
            assertTrue(controller.stepUpInProgress)

            controller.reconcileObservedSubscription(subB, subjectB)
            assertFalse(controller.stepUpInProgress)
            assertNull(controller.activeStepUpVerification)
            stepUpACallback?.invoke(BillingStepUpVerification("https://portal.nousresearch.com/a", "A-CODE"))
            assertNull(controller.activeStepUpVerification)

            controller.launchStepUp(this)
            runCurrent()
            val verifB = BillingStepUpVerification("https://portal.nousresearch.com/b", "B-CODE")
            stepUpBCallback?.invoke(verifB)
            stepUpADeferred.complete(Result.success(BillingStepUpResult(ok = true, granted = true)))
            runCurrent()
            assertTrue(controller.stepUpInProgress)
            assertEquals(verifB, controller.activeStepUpVerification)
            assertEquals(0, actions.refreshCalls)
            controller.cancelStepUp()
            stepUpBDeferred.cancel()
            runCurrent()

            // 2. Resume: late A response never closes B's newly opened dialog or sets verification state.
            controller.reconcileObservedSubscription(subA, subjectA)
            val resumeADeferred = CompletableDeferred<Result<BillingMutationResult>>()
            actions.resumeResult = { resumeADeferred.await() }
            controller.openResumeDialog(subA, subjectA)
            val resumeJobA = launch { controller.confirmResumeSubscription(subA, subjectA) }
            runCurrent()
            controller.reconcileObservedSubscription(subB, subjectB)
            controller.openResumeDialog(subB, subjectB)
            resumeADeferred.complete(Result.success(BillingMutationResult(ok = true)))
            resumeJobA.join()
            assertNotNull(controller.resumeConfirmDialog)
            assertNull(controller.activeResumeVerification)
            assertEquals(0, actions.refreshCalls)

            // 3. Auto-reload: late A response never closes B's dialog or leaks errors to B.
            controller.reconcileObservedSubscription(subA, subjectA)
            val autoReloadADeferred = CompletableDeferred<Result<BillingMutationResult>>()
            actions.autoReloadResult = { _, _, _ -> autoReloadADeferred.await() }
            val autoJobA = launch { controller.updateAutoReload(true, 5.0, 20.0, subjectA) }
            runCurrent()
            controller.reconcileObservedSubscription(subB, subjectB)
            controller.openAutoReloadDialog()
            autoReloadADeferred.complete(Result.success(BillingMutationResult(ok = true)))
            autoJobA.join()
            assertTrue(controller.showAutoReloadDialog)
            assertEquals(0, actions.refreshCalls)
            assertNull(controller.effectiveBoundError(AccountPlanUiState(), subjectB))

            // 4. Keep-going: late A error never leaks onto B.
            controller.reconcileObservedSubscription(subA, subjectA)
            val keepGoingADeferred = CompletableDeferred<Result<BillingMutationResult>>()
            actions.keepGoingResult = { keepGoingADeferred.await() }
            val keepGoingJobA = launch { controller.updateKeepGoing(false, subjectA) }
            runCurrent()
            controller.reconcileObservedSubscription(subB, subjectB)
            keepGoingADeferred.complete(
                Result.success(
                    BillingMutationResult(ok = false, error = BillingEnvelopeError("validation_failed", "bad A")),
                ),
            )
            keepGoingJobA.join()
            assertNull(controller.effectiveBoundError(AccountPlanUiState(), subjectB))
            assertEquals(0, actions.refreshCalls)

            // 5. Free-tier: late A success never refreshes B and late A error never leaks onto B.
            controller.reconcileObservedSubscription(subA, subjectA)
            val freeTierADeferred = CompletableDeferred<Result<FreeTierStatusSnapshot>>()
            actions.freeTierResult = { freeTierADeferred.await() }
            val freeTierJobA = launch { controller.provisionFreeTier(subjectA) }
            runCurrent()
            controller.reconcileObservedSubscription(subB, subjectB)
            freeTierADeferred.complete(Result.success(FreeTierStatusSnapshot(supported = true, active = true)))
            freeTierJobA.join()
            assertEquals(0, actions.refreshCalls)

            // Explicit stale subject A calls while B is active produce zero writes.
            val beforeResume = actions.resumeCalls
            val beforeAuto = actions.autoReloadCalls.size
            val beforeKeep = actions.keepGoingCalls.size
            val beforeFree = actions.freeTierCalls
            controller.confirmResumeSubscription(subA, subjectA)
            controller.updateAutoReload(true, 10.0, 30.0, subjectA)
            controller.updateKeepGoing(true, subjectA)
            controller.provisionFreeTier(subjectA)
            assertEquals(beforeResume, actions.resumeCalls)
            assertEquals(beforeAuto, actions.autoReloadCalls.size)
            assertEquals(beforeKeep, actions.keepGoingCalls.size)
            assertEquals(beforeFree, actions.freeTierCalls)
        }

    @Test
    fun previewTargetMismatchFailsClosedWithZeroWritesAndUnknownProrationAmountIsAllowed() =
        runTest {
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()

            actions.previewResult = {
                Result.success(SubscriptionPreviewResult(ok = true, targetTierId = "tier_other", effect = "charge_now"))
            }
            controller.previewTier("tier_max", defaultSubject)
            assertNull(controller.previewDialog)
            assertEquals("preview_rejected", controller.localBoundError?.error?.code)

            actions.previewResult = {
                Result.success(SubscriptionPreviewResult(ok = true, targetTierId = "   ", effect = "charge_now"))
            }
            controller.previewTier("tier_max", defaultSubject)
            assertNull(controller.previewDialog)
            assertEquals("preview_rejected", controller.localBoundError?.error?.code)

            val wrongDialogState =
                subscriptionPreviewDialogState(
                    preview = SubscriptionPreviewResult(ok = true, targetTierId = "tier_other", effect = "charge_now"),
                    requestedTierId = "tier_max",
                    submitting = false,
                )
            assertFalse(wrongDialogState.targetMatchesRequest)
            assertFalse(wrongDialogState.confirmEnabled)
            assertNotNull(wrongDialogState.mismatchWarning)

            val blankDialogState =
                subscriptionPreviewDialogState(
                    preview = SubscriptionPreviewResult(ok = true, targetTierId = "", effect = "charge_now"),
                    requestedTierId = "tier_max",
                    submitting = false,
                )
            assertFalse(blankDialogState.targetMatchesRequest)
            assertFalse(blankDialogState.confirmEnabled)

            // Valid matching preview with unknown proration amount (amountDueNowCents == null) is allowed cleanly.
            actions.previewResult = { tierId ->
                Result.success(
                    SubscriptionPreviewResult(
                        ok = true,
                        targetTierId = tierId,
                        targetTierName = "Max",
                        effect = "charge_now",
                        amountDueNowCents = null,
                    ),
                )
            }
            controller.previewTier("tier_max", defaultSubject)
            assertNotNull(controller.previewDialog)
            val unknownAmountState =
                subscriptionPreviewDialogState(
                    preview = controller.previewDialog!!,
                    requestedTierId = controller.previewDialogRequestedTierId,
                    submitting = false,
                )
            assertTrue(unknownAmountState.targetMatchesRequest)
            assertTrue(unknownAmountState.confirmEnabled)
            assertNull(unknownAmountState.mismatchWarning)
            assertTrue(unknownAmountState.amountSummary?.contains("按比例立即结算") == true)

            // Mismatched tier passed to executeUpgrade / scheduleTierChange fails closed with zero writes.
            controller.executeUpgrade("tier_other", subject = defaultSubject)
            assertTrue(actions.upgradeCalls.isEmpty())
            assertEquals("preview_rejected", controller.localBoundError?.error?.code)

            controller.previewTier("tier_max", defaultSubject)
            controller.scheduleTierChange("tier_other", cancel = false, subject = defaultSubject)
            assertTrue(actions.scheduleCalls.isEmpty())
            assertEquals("preview_rejected", controller.localBoundError?.error?.code)

            // Matching tier executes cleanly even when amountDueNowCents == null.
            controller.previewTier("tier_max", defaultSubject)
            controller.executeUpgrade("tier_max", subject = defaultSubject)
            assertEquals(1, actions.upgradeCalls.size)
            assertEquals("tier_max", actions.upgradeCalls.single().first)
        }

    @Test
    fun completedConfirmedReceiptReplacesStaleVerifyingCopyAndWindowedPlanKeepsKeepGoingToggleVisible() {
        val unconfirmedCompleted =
            SubscriptionUpgradeReceipt(
                outcome = SubscriptionUpgradeOutcomeKind.COMPLETED,
                targetTierId = "tier_max",
                targetTierName = "Max",
                status = "upgraded",
                reason = null,
                recoveryUrl = null,
                message = "已提交升级至 Max，正在核对最新订阅状态",
                confirmedBySubscriptionState = false,
            )
        val (pendingMsg, pendingPortal) = upgradeReceiptDisplayState(unconfirmedCompleted)
        assertEquals("已提交升级至 Max，正在核对最新订阅状态", pendingMsg)
        assertFalse(pendingPortal)

        val (confirmedMsg, confirmedPortal) = upgradeReceiptDisplayState(unconfirmedCompleted.copy(confirmedBySubscriptionState = true))
        assertEquals("已确认当前方案为 Max。", confirmedMsg)
        assertFalse(confirmedPortal)

        val unavailableWithToggle = usageCardDisplayState(BillingUsageModel(available = false), keepGoingOnCredits = true)
        assertTrue(unavailableWithToggle.showUnavailableNotice)
        assertTrue(unavailableWithToggle.showKeepGoingToggle)

        val windowedWithToggle =
            usageCardDisplayState(
                BillingUsageModel(available = false, usageWindows = listOf(UsageWindowGauge("5h Window", 35.0))),
                keepGoingOnCredits = false,
            )
        assertFalse(windowedWithToggle.showUnavailableNotice)
        assertTrue(windowedWithToggle.showKeepGoingToggle)

        val withoutToggle = usageCardDisplayState(BillingUsageModel(available = false), keepGoingOnCredits = null)
        assertFalse(withoutToggle.showKeepGoingToggle)
    }

    @Test
    fun distinctBotKeySeparatesSameServerSameUserMissingOrgSubjects() {
        val stateBotA =
            AccountPlanUiState(
                serverLabel = "https://a.example",
                serverUserId = "user-1",
                botKey = "bot-alpha",
            )
        val stateBotB =
            AccountPlanUiState(
                serverLabel = "https://a.example",
                serverUserId = "user-1",
                botKey = "bot-beta",
            )
        val subA = stateBotA.billingSubjectIdentity()
        val subB = stateBotB.billingSubjectIdentity()
        assertEquals("bot-alpha", subA.botKey)
        assertEquals("bot-beta", subB.botKey)
        assertNotEquals(subA.storageKey(), subB.storageKey())

        val actions = FakeAccountPlanActions()
        val controller = AccountPlanOperationController(actions, sequentialCoordinator())
        controller.idempotency.recordChargeAccepted("charge", "25.00", "chg_bot_a", "k-a", subjectKey = subA.storageKey())
        assertEquals(listOf("chg_bot_a"), controller.pendingChargesForSubject(subA).map { it.chargeId })
        assertTrue(controller.pendingChargesForSubject(subB).isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stepUpRefreshAndWriteLockCoverBothGrantedTrueAndFalseAcrossAccountSwitchAndPortalOpenDoesNotSwitch() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B", botKey = "bot-1")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val subB = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.reconcileObservedSubscription(subA, subjectA)

            // Opening Portal alone is read-only navigation, not an account switch.
            controller.openTopUpDialog()
            assertTrue(controller.openPortal("https://portal.nousresearch.com/billing", subject = subjectA))
            assertTrue(controller.showTopUpDialog)
            assertFalse(controller.isAccountVerificationBlockingWrites)
            assertEquals(0, actions.refreshCalls)

            // Case 1: granted == true with slow verification refresh that switches A -> B.
            val refreshDeferred1 = CompletableDeferred<Result<Unit>>()
            actions.refreshResult = { refreshDeferred1.await() }
            actions.stepUpHandler = { Result.success(BillingStepUpResult(ok = true, granted = true)) }
            val stepJob1 = launch { controller.requestStepUp() }
            runCurrent()
            assertFalse(controller.stepUpInProgress)
            assertTrue(controller.postStepUpVerificationInFlight)
            assertTrue(controller.isAccountVerificationBlockingWrites)
            assertEquals(1, actions.refreshCalls)

            // Old account A confirm/pay writes are blocked while post-step-up refresh is still pending.
            controller.executeTopUp(25.0, subject = subjectA)
            controller.executeUpgrade("tier_max", subject = subjectA)
            controller.scheduleTierChange("tier_starter", cancel = false, subject = subjectA)
            controller.updateAutoReload(true, 5.0, 20.0, subjectA)
            controller.updateKeepGoing(false, subjectA)
            controller.provisionFreeTier(subjectA)
            assertTrue(actions.topUpCalls.isEmpty())
            assertTrue(actions.upgradeCalls.isEmpty())
            assertTrue(actions.scheduleCalls.isEmpty())
            assertTrue(actions.autoReloadCalls.isEmpty())
            assertTrue(actions.keepGoingCalls.isEmpty())
            assertEquals(0, actions.freeTierCalls)
            assertEquals("account_verification_pending", controller.localBoundError?.error?.code)

            // Account switched A -> B while refresh is pending, then refresh completes.
            controller.reconcileObservedSubscription(subB, subjectB)
            refreshDeferred1.complete(Result.success(Unit))
            stepJob1.join()
            assertFalse(controller.postStepUpVerificationInFlight)
            assertFalse(controller.isAccountVerificationBlockingWrites)
            controller.executeTopUp(25.0, subject = subjectA)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("stale_target", controller.localBoundError?.error?.code)

            // Case 2: granted == false also triggers read-only refresh and blocks writes during slow refresh.
            controller.reconcileObservedSubscription(subA, subjectA)
            val refreshDeferred2 = CompletableDeferred<Result<Unit>>()
            actions.refreshResult = { refreshDeferred2.await() }
            actions.stepUpHandler = { Result.success(BillingStepUpResult(ok = true, granted = false)) }
            val stepJob2 = launch { controller.requestStepUp() }
            runCurrent()
            assertFalse(controller.stepUpInProgress)
            assertTrue(controller.postStepUpVerificationInFlight)
            assertTrue(controller.isAccountVerificationBlockingWrites)
            assertEquals(2, actions.refreshCalls)
            assertEquals("insufficient_scope", controller.localBoundError?.error?.code)
            assertTrue(
                controller.localBoundError
                    ?.error
                    ?.message
                    ?.contains("不会据此判定扣费结果") == true,
            )

            controller.executeTopUp(50.0, subject = subjectA)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("account_verification_pending", controller.localBoundError?.error?.code)

            controller.reconcileObservedSubscription(subB, subjectB)
            refreshDeferred2.complete(Result.success(Unit))
            stepJob2.join()
            assertFalse(controller.postStepUpVerificationInFlight)
            assertNull(controller.effectiveBoundError(AccountPlanUiState(), subjectB))
            controller.executeTopUp(50.0, subject = subjectA)
            assertTrue(actions.topUpCalls.isEmpty())
        }

    @Test
    fun genericPortalReturnRefreshesOverviewDespitePendingChargeAndFormalPersonalFreeFirstSubscribeBuildsUrl() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-42", "Org 42")
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()
            controller.idempotency.recordChargeAccepted("charge", "25.00", "chg_live", "k-1", subjectKey = subjectA.storageKey())

            // Generic billing portal trip (chargeId == null) refreshes full overview even when a pending charge exists.
            assertTrue(controller.openPortal("https://portal.nousresearch.com/billing", subject = subjectA, chargeId = null))
            controller.onLifecyclePause()
            controller.verifyOnReturnToSameSubject(subjectA)
            assertEquals(1, actions.refreshCalls)
            assertTrue(actions.pollCalls.isEmpty())

            // Charge-bound portal trip polls that charge directly; default settled poll triggers a follow-up refresh.
            assertTrue(controller.openPortal("https://portal.nousresearch.com/billing", subject = subjectA, chargeId = "chg_live"))
            controller.onLifecyclePause()
            controller.verifyOnReturnToSameSubject(subjectA)
            assertEquals(2, actions.refreshCalls)
            assertEquals(listOf("chg_live"), actions.pollCalls)
            assertNull(controller.idempotency.pendingChargeIdFor("charge", "25.00", subjectKey = subjectA.storageKey()))

            // Formal personal Free first-subscribe is distinct from anonymous trial, existing paid plans, and team plans.
            val personalFree =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    canChangePlan = true,
                    paidPlan = false,
                    context = "personal",
                    orgId = "org_42",
                    currentTierId = null,
                    portalUrl = "https://portal.nousresearch.com/billing?tab=old",
                    tiers = listOf(SubscriptionTierOption(id = "tier_pro", name = "Pro", priceDisplay = "$20/mo")),
                )
            assertTrue(isFormalPersonalFreeFirstSubscribe(personalFree, isAnonymousFreeTier = false))
            assertFalse(isFormalPersonalFreeFirstSubscribe(personalFree, isAnonymousFreeTier = true))
            assertFalse(isFormalPersonalFreeFirstSubscribe(personalFree.copy(currentTierId = "tier_pro")))
            assertFalse(isFormalPersonalFreeFirstSubscribe(personalFree.copy(paidPlan = true)))
            assertFalse(isFormalPersonalFreeFirstSubscribe(personalFree.copy(loggedIn = false)))
            assertFalse(isFormalPersonalFreeFirstSubscribe(personalFree.copy(canChangePlan = false)))
            assertFalse(isFormalPersonalFreeFirstSubscribe(personalFree.copy(context = "team")))

            assertEquals(
                "https://portal.nousresearch.com/manage-subscription?org_id=org_42&plan=tier_pro",
                buildManageSubscriptionSubscribeUrl(personalFree, "tier_pro")?.toString(),
            )
            assertEquals(
                "https://portal.nousresearch.com/manage-subscription?plan=tier_pro",
                buildManageSubscriptionSubscribeUrl(personalFree.copy(orgId = null), "tier_pro")?.toString(),
            )
            assertNull(buildManageSubscriptionSubscribeUrl(personalFree.copy(portalUrl = "http://insecure.invalid"), "tier_pro"))
            assertNull(buildManageSubscriptionSubscribeUrl(personalFree, "  "))
        }

    @Test
    fun failedPostStepUpRefreshKeepsWritesLockedSurfacesRetryBannerAndUnlocksOnSuccessfulRetry() =
        runTest {
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator()).bindDefaultSubject()

            // Case 1: granted == true with failed post-step-up refresh (Result.failure).
            actions.stepUpHandler = { Result.success(BillingStepUpResult(ok = true, granted = true)) }
            actions.refreshResult = { Result.failure(IOException("offline after step-up")) }
            controller.requestStepUp()

            assertTrue(controller.postStepUpVerificationInFlight)
            assertTrue(controller.postStepUpVerificationFailed)
            assertTrue(controller.isAccountVerificationBlockingWrites)
            val banner1 = controller.localBoundError
            assertNotNull(banner1)
            assertEquals("account_verification_refresh_failed", banner1!!.error.code)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), banner1.retryAction)
            assertEquals("刷新核对当前账号", retryButtonLabel(banner1))

            // Blocked write must NOT overwrite the reachable RetryRead(Refresh) banner or send any write.
            controller.executeTopUp(25.0, subject = defaultSubject)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals(banner1, controller.localBoundError)

            // Retrying refresh and succeeding unlocks writes cleanly.
            actions.refreshResult = { Result.success(Unit) }
            controller.retry(banner1)
            assertFalse(controller.postStepUpVerificationInFlight)
            assertFalse(controller.postStepUpVerificationFailed)
            assertFalse(controller.isAccountVerificationBlockingWrites)
            assertNull(controller.localBoundError)

            // Case 2: granted == false where refresh throws a non-cancellation exception directly.
            actions.stepUpHandler = { Result.success(BillingStepUpResult(ok = true, granted = false)) }
            actions.refreshResult = { throw IllegalStateException("unexpected refresh crash") }
            controller.requestStepUp()

            assertTrue(controller.postStepUpVerificationInFlight)
            assertTrue(controller.postStepUpVerificationFailed)
            assertTrue(controller.isAccountVerificationBlockingWrites)
            val banner2 = controller.localBoundError
            assertNotNull(banner2)
            assertEquals("account_verification_refresh_failed", banner2!!.error.code)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), banner2.retryAction)
            assertEquals("刷新核对当前账号", retryButtonLabel(banner2))

            controller.executeUpgrade("tier_max", subject = defaultSubject)
            assertTrue(actions.upgradeCalls.isEmpty())
            assertEquals(banner2, controller.localBoundError)

            actions.refreshResult = { Result.success(Unit) }
            controller.retry(banner2)
            assertFalse(controller.postStepUpVerificationInFlight)
            assertFalse(controller.postStepUpVerificationFailed)
            assertFalse(controller.isAccountVerificationBlockingWrites)

            // Writes work normally again once verification refresh succeeds.
            controller.executeTopUp(25.0, subject = defaultSubject)
            assertEquals(1, actions.topUpCalls.size)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun incompleteOrgIdentityBlocksWritePriorVerifyDoesNotLeakLateA1TimeoutKeepsA2ChargeIdAndPersistFailureStopsSend() =
        runTest {
            val subjectAWithOrgId = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subjectAMissingOrg = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B", botKey = "bot-1")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val subB = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")

            // 1. subscription.state timed out while billing.state had orgName: must not mint a fresh key.
            val actions1 = FakeAccountPlanActions()
            val coord1 = sequentialCoordinator()
            val controller1 = AccountPlanOperationController(actions1, coord1)
            coord1.recordChargeAccepted("charge", "25.00", "chg_orig_a", "orig-key-a", subjectKey = subjectAWithOrgId.storageKey())
            controller1.reconcileObservedSubscription(subscription = null, observedSubject = subjectAMissingOrg)

            controller1.executeTopUp(25.0, subject = subjectAMissingOrg)
            assertTrue(actions1.topUpCalls.isEmpty())
            assertEquals("org_identity_unverified", controller1.localBoundError?.error?.code)
            assertTrue(
                controller1.localBoundError
                    ?.error
                    ?.message
                    ?.contains("待核对账单记录") == true,
            )
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), controller1.localBoundError?.retryAction)

            controller1.executeUpgrade("tier_max", subject = subjectAMissingOrg)
            assertTrue(actions1.upgradeCalls.isEmpty())
            assertEquals("org_identity_unverified", controller1.localBoundError?.error?.code)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), controller1.localBoundError?.retryAction)

            // 2. Cross-subject priorVerify must NOT leak from A's poll timeout onto B's failed refresh.
            val actions2 = FakeAccountPlanActions()
            val controller2 = AccountPlanOperationController(actions2, sequentialCoordinator())
            controller2.reconcileObservedSubscription(subA, subjectAWithOrgId)
            actions2.pollResult = { Result.failure(IOException("poll timeout A")) }
            controller2.pollCharge("chg_a_timeout", subjectAWithOrgId)
            assertTrue(controller2.localBoundError?.retryAction is BoundRetryAction.VerifyReconcile)

            controller2.reconcileObservedSubscription(subB, subjectB)
            actions2.refreshResult = { Result.failure(IOException("refresh fail B")) }
            controller2.refresh()
            val bBanner = controller2.localBoundError
            assertNotNull(bBanner)
            assertEquals(AccountPlanOperation.Refresh, bBanner!!.operation)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), bBanner.retryAction)
            assertFalse(bBanner.retryAction is BoundRetryAction.VerifyReconcile)

            // 3. Late A1 timeout after A2 got chargeId (A1 -> B -> A) must NOT downgrade A2's chargeId.
            val actions3 = FakeAccountPlanActions()
            val topUpA1Deferred = CompletableDeferred<Result<BillingChargeResult>>()
            var callSeq = 0
            actions3.topUpResult = { _, key ->
                if (++callSeq == 1) {
                    topUpA1Deferred.await()
                } else {
                    Result.success(BillingChargeResult(ok = true, chargeId = "chg_a2", idempotencyKey = key))
                }
            }
            actions3.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending")) }
            val controller3 = AccountPlanOperationController(actions3, sequentialCoordinator())
            controller3.reconcileObservedSubscription(subA, subjectAWithOrgId)
            val jobA1 = launch { controller3.executeTopUp(25.0, subject = subjectAWithOrgId) }
            runCurrent()

            controller3.reconcileObservedSubscription(subB, subjectB)
            controller3.reconcileObservedSubscription(subA, subjectAWithOrgId)
            controller3.executeTopUp(25.0, subject = subjectAWithOrgId)
            assertEquals("chg_a2", controller3.idempotency.pendingChargeIdFor("charge", "25.00", subjectAWithOrgId.storageKey()))

            topUpA1Deferred.complete(Result.failure(IOException("A1 timed out late")))
            jobA1.join()
            assertEquals("chg_a2", controller3.idempotency.pendingChargeIdFor("charge", "25.00", subjectAWithOrgId.storageKey()))
            assertTrue(controller3.pendingUnconfirmedWritesForSubject(subjectAWithOrgId).isEmpty())

            // 4. Pre-send persistence failure fails closed with zero writes sent.
            val actions4 = FakeAccountPlanActions()
            val failPersistCoord = BillingIdempotencyCoordinator(keyGenerator = { "k-fail" }, persist = { false })
            val controller4 = AccountPlanOperationController(actions4, failPersistCoord)
            controller4.reconcileObservedSubscription(subA, subjectAWithOrgId)
            controller4.executeTopUp(25.0, subject = subjectAWithOrgId)
            controller4.executeUpgrade("tier_max", subject = subjectAWithOrgId)
            assertTrue(actions4.topUpCalls.isEmpty())
            assertTrue(actions4.upgradeCalls.isEmpty())
            assertEquals("persistence_failed", controller4.localBoundError?.error?.code)
            assertFalse(failPersistCoord.hasPendingVerification)
        }

    @Test
    fun loggedOutOrMissingOrgSubscriptionContradictingBillingBlocksDuplicateChargeByOrgName() =
        runTest {
            val subjectAWithOrgId = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subjectAMissingOrg = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val actions = FakeAccountPlanActions()
            val coord = sequentialCoordinator()
            val controller = AccountPlanOperationController(actions, coord)
            coord.recordChargeAccepted("charge", "25.00", "chg_orig_a", "orig-key-a", subjectKey = subjectAWithOrgId.storageKey())

            // Upstream {ok:true, logged_in:false, org_id:null, error:null} contradicting billing.can_charge=true.
            val loggedOutSub = SubscriptionStateSnapshot(ok = true, loggedIn = false, orgId = null, error = null)
            controller.reconcileObservedSubscription(loggedOutSub, subjectAMissingOrg)
            controller.executeTopUp(25.0, subject = subjectAMissingOrg)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            assertTrue(
                controller.localBoundError
                    ?.error
                    ?.message
                    ?.contains("待核对账单记录") == true,
            )
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), controller.localBoundError?.retryAction)

            // Same contradiction with non-blank orgId still fails closed while subscription.logged_in == false.
            controller.reconcileObservedSubscription(loggedOutSub, subjectAWithOrgId)
            controller.executeTopUp(25.0, subject = subjectAWithOrgId)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)

            // Even {ok:true, logged_in:true, org_id:null, error:null} blocks minting a new key when an orgId order exists.
            val missingOrgLoggedInSub = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = null, error = null)
            controller.reconcileObservedSubscription(missingOrgLoggedInSub, subjectAMissingOrg)
            controller.executeTopUp(25.0, subject = subjectAMissingOrg)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)

            // Once subscription verifies logged_in=true + org_id="org-a", same-amount top-up polls existing chargeId.
            val verifiedSubA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            controller.reconcileObservedSubscription(verifiedSubA, subjectAWithOrgId)
            actions.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending")) }
            controller.executeTopUp(25.0, subject = subjectAWithOrgId)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals(listOf("chg_orig_a"), actions.pollCalls)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stepUpReverificationTimeoutWithSameOrgMissingOrgIdKeepsWriteLockAndErrorAndBlocksAllMutations() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subjectAMissingOrg = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subA =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-a",
                    orgName = "Org A",
                    currentTierId = "tier_pro",
                    pendingChange = PendingSubscriptionChange(kind = "cancellation"),
                )
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.reconcileObservedSubscription(subA, subjectA)

            actions.stepUpHandler = { Result.success(BillingStepUpResult(ok = true, granted = true)) }
            actions.refreshResult = {
                // Simulate Routes emitting an incomplete snapshot (missing orgId) while reporting refresh failure.
                controller.reconcileObservedSubscription(subscription = null, observedSubject = subjectAMissingOrg)
                Result.failure(IOException("subscription.state timeout"))
            }
            controller.requestStepUp()

            // Incomplete same-org snapshot must NOT clear the write lock or hide the retryable error banner.
            assertTrue(controller.postStepUpVerificationInFlight)
            assertTrue(controller.postStepUpVerificationFailed)
            assertTrue(controller.isAccountVerificationBlockingWrites)
            val banner = controller.effectiveBoundError(AccountPlanUiState(), subjectAMissingOrg)
            assertNotNull(banner)
            assertEquals("account_verification_refresh_failed", banner!!.error.code)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), banner.retryAction)

            // ALL billing mutations stay blocked with zero writes sent.
            controller.openResumeDialog(subA, subjectA)
            controller.updateAutoReload(true, 5.0, 20.0, subjectAMissingOrg)
            controller.updateKeepGoing(false, subjectAMissingOrg)
            controller.executeUpgrade("tier_max", subject = subjectAMissingOrg)
            controller.executeTopUp(25.0, subject = subjectAMissingOrg)
            controller.scheduleTierChange("tier_starter", cancel = false, subject = subjectAMissingOrg)
            controller.confirmResumeSubscription(subA, subjectA)
            controller.provisionFreeTier(subjectAMissingOrg)
            assertTrue(actions.autoReloadCalls.isEmpty())
            assertTrue(actions.keepGoingCalls.isEmpty())
            assertTrue(actions.upgradeCalls.isEmpty())
            assertTrue(actions.topUpCalls.isEmpty())
            assertTrue(actions.scheduleCalls.isEmpty())
            assertEquals(0, actions.resumeCalls)
            assertEquals(0, actions.freeTierCalls)
            assertEquals(banner, controller.effectiveBoundError(AccountPlanUiState(), subjectAMissingOrg))

            // Successful retry restores verified state and unlocks writes.
            actions.refreshResult = {
                controller.reconcileObservedSubscription(subA, subjectA)
                Result.success(Unit)
            }
            controller.retry(banner)
            assertFalse(controller.postStepUpVerificationInFlight)
            assertFalse(controller.postStepUpVerificationFailed)
            assertFalse(controller.isAccountVerificationBlockingWrites)
            controller.updateAutoReload(true, 5.0, 20.0, subjectA)
            assertEquals(1, actions.autoReloadCalls.size)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sameAmountNewKeyA3IsUnaffectedByLateResponseForOldKeyA1() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val actions = FakeAccountPlanActions()
            val deferredA1 = CompletableDeferred<Result<BillingChargeResult>>()
            var callCount = 0
            var seq = 0
            val coord = BillingIdempotencyCoordinator(keyGenerator = { "key-${++seq}" })
            actions.topUpResult = { _, key ->
                when (++callCount) {
                    1 -> deferredA1.await()
                    else -> Result.success(BillingChargeResult(ok = true, chargeId = "chg_a3", idempotencyKey = key))
                }
            }
            actions.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending")) }
            val controller = AccountPlanOperationController(actions, coord)
            controller.reconcileObservedSubscription(subA, subjectA)

            // Start A1 with key-1 (in flight), then explicitly start A3 with pinned key-3.
            val jobA1 = launch { controller.executeTopUp(25.0, subject = subjectA) }
            runCurrent()
            controller.reconcileObservedSubscription(
                SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B"),
                BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B", botKey = "bot-1"),
            )
            controller.reconcileObservedSubscription(subA, subjectA)
            controller.executeTopUp(25.0, pinnedKey = "key-a3", subject = subjectA)
            assertEquals("chg_a3", coord.pendingChargeIdFor("charge", "25.00", subjectA.storageKey()))
            assertEquals("key-a3", coord.keyFor("charge", "25.00", subjectA.storageKey()))

            // Late settled response carrying old key-1 must NOT overwrite A3's key or chargeId or trigger poll for chg_a1.
            deferredA1.complete(Result.success(BillingChargeResult(ok = true, chargeId = "chg_a1_late", idempotencyKey = "key-1")))
            jobA1.join()
            assertEquals("chg_a3", coord.pendingChargeIdFor("charge", "25.00", subjectA.storageKey()))
            assertEquals("key-a3", coord.keyFor("charge", "25.00", subjectA.storageKey()))
            assertEquals("chg_a3", controller.localChargeStatus?.chargeId)
            assertEquals(listOf("chg_a3"), actions.pollCalls)
        }

    @Test
    fun authoritativeLoggedOutSubscriptionAfterVerifiedOrgAFailsClosedWhilePreservingLockAndBanner() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subjectAMissingOrgSameName = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subjectAMissingOrgBlankName = BillingSubjectIdentity("https://a.example", "user-1", null, null, botKey = "bot-1")
            val verifiedSubA =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-a",
                    orgName = "Org A",
                    currentTierId = "tier_pro",
                    pendingChange = PendingSubscriptionChange(kind = "cancellation"),
                )
            val signedOutSub = SubscriptionStateSnapshot(ok = true, loggedIn = false, orgId = null, error = null)
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.reconcileObservedSubscription(verifiedSubA, subjectA)

            // Trigger a failed step-up verification refresh so lock + error banner are active.
            actions.stepUpHandler = { Result.success(BillingStepUpResult(ok = true, granted = true)) }
            actions.refreshResult = { Result.failure(IOException("transient error")) }
            controller.requestStepUp()
            assertTrue(controller.postStepUpVerificationInFlight)
            val priorBanner = controller.localBoundError
            assertNotNull(priorBanner)

            // Authoritative sign-out arrives with orgName="Org A" (or blank orgName):
            // lastObservedSubscription updates to loggedIn=false while preserving lock + banner.
            controller.reconcileObservedSubscription(signedOutSub, subjectAMissingOrgSameName)
            assertTrue(controller.postStepUpVerificationInFlight)
            assertEquals(priorBanner, controller.effectiveBoundError(AccountPlanUiState(), subjectAMissingOrgSameName))

            controller.reconcileObservedSubscription(signedOutSub, subjectAMissingOrgBlankName)
            assertTrue(controller.postStepUpVerificationInFlight)
            assertEquals(priorBanner, controller.effectiveBoundError(AccountPlanUiState(), subjectAMissingOrgBlankName))

            // Even after clearing the step-up lock via a subsequent refresh that returns signedOutSub,
            // lastObservedSubscription.loggedIn == false still blocks ALL billing mutations with zero writes.
            actions.refreshResult = {
                controller.reconcileObservedSubscription(signedOutSub, subjectAMissingOrgBlankName)
                Result.success(Unit)
            }
            controller.retry(priorBanner!!)
            assertFalse(controller.postStepUpVerificationInFlight)

            controller.openResumeDialog(verifiedSubA, subjectA)
            controller.executeTopUp(25.0, subject = subjectA)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            controller.executeUpgrade("tier_max", subject = subjectA)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            controller.scheduleTierChange("tier_starter", cancel = false, subject = subjectA)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            controller.confirmResumeSubscription(verifiedSubA, subjectA)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            controller.updateAutoReload(true, 5.0, 20.0, subjectA)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            controller.updateKeepGoing(false, subjectA)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            controller.provisionFreeTier(subjectA)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)

            assertTrue(actions.topUpCalls.isEmpty())
            assertTrue(actions.upgradeCalls.isEmpty())
            assertTrue(actions.scheduleCalls.isEmpty())
            assertEquals(0, actions.resumeCalls)
            assertTrue(actions.autoReloadCalls.isEmpty())
            assertTrue(actions.keepGoingCalls.isEmpty())
            assertEquals(0, actions.freeTierCalls)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun loadingAndUnverifiedSubscriptionBlockPreviewAndMutationsEvenWithPriorOrgId() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subjectAMissingOrg = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A", currentTierId = "tier_pro")
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions, sequentialCoordinator())
            controller.reconcileObservedSubscription(subA, subjectA)

            // Open a valid preview dialog, then mark overview loading == true.
            controller.previewTier("tier_max", subjectA)
            assertNotNull(controller.previewDialog)
            controller.onOverviewLoadingChanged(true)
            assertTrue(controller.isAccountVerificationBlockingWrites)

            // Preview and commit are blocked while loading == true, preserving the open draft/dialog.
            controller.previewTier("tier_ultra", subjectA)
            controller.executeUpgrade("tier_max", subject = subjectA)
            controller.executeTopUp(25.0, subject = subjectA)
            assertEquals(listOf("tier_max"), actions.previewCalls)
            assertTrue(actions.upgradeCalls.isEmpty())
            assertTrue(actions.topUpCalls.isEmpty())
            assertNotNull(controller.previewDialog)

            // Loading finishes with subscription timeout (null) while old subjectA still has non-blank orgId.
            controller.onOverviewLoadingChanged(false)
            controller.reconcileObservedSubscription(subscription = null, observedSubject = subjectAMissingOrg)
            assertTrue(controller.isSubscriptionUnverified)

            controller.previewTier("tier_ultra", subjectA)
            controller.executeUpgrade("tier_max", subject = subjectA)
            controller.executeTopUp(25.0, subject = subjectA)
            controller.updateAutoReload(true, 5.0, 20.0, subjectA)
            controller.updateKeepGoing(false, subjectA)
            controller.scheduleTierChange("tier_starter", cancel = false, subject = subjectA)
            controller.provisionFreeTier(subjectA)
            assertEquals(listOf("tier_max"), actions.previewCalls)
            assertTrue(actions.upgradeCalls.isEmpty())
            assertTrue(actions.topUpCalls.isEmpty())
            assertTrue(actions.autoReloadCalls.isEmpty())
            assertTrue(actions.keepGoingCalls.isEmpty())
            assertTrue(actions.scheduleCalls.isEmpty())
            assertEquals(0, actions.freeTierCalls)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)

            // Fresh complete subscription snapshot restores verified state and unlocks actions.
            controller.reconcileObservedSubscription(subA, subjectA)
            assertFalse(controller.isSubscriptionUnverified)
            controller.previewTier("tier_max", subjectA)
            controller.executeUpgrade("tier_max", subject = subjectA)
            assertEquals(1, actions.upgradeCalls.size)
        }

    @Test
    fun orgNamePendingOrderIsAdoptedWhenOrgIdArrivesAndSettledOrderCannotBeRepended() =
        runTest {
            val subjectOrgNameOnly = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subjectWithOrgId = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subOrgNameOnly = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = null, orgName = "Org A")
            val subWithOrgId = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val actions = FakeAccountPlanActions()
            val coord = sequentialCoordinator()
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_name_1", idempotencyKey = key))
            }
            actions.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending")) }
            val controller = AccountPlanOperationController(actions, coord)

            // 1. Pending order created while subscription had logged_in=true, org_id=null (orgName-keyed).
            controller.reconcileObservedSubscription(subOrgNameOnly, subjectOrgNameOnly)
            controller.executeTopUp(25.0, subject = subjectOrgNameOnly)
            assertEquals(listOf(25.0 to "key-1"), actions.topUpCalls)
            assertEquals("chg_name_1", coord.pendingChargeIdFor("charge", "25.00", subjectOrgNameOnly.storageKey()))

            // 2. org_id="org-a" later arrives -> retrying same amount adopts order and polls chg_name_1 (NO 2nd charge!).
            controller.reconcileObservedSubscription(subWithOrgId, subjectWithOrgId)
            assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectOrgNameOnly.storageKey()))
            assertEquals("chg_name_1", coord.pendingChargeIdFor("charge", "25.00", subjectWithOrgId.storageKey()))
            controller.executeTopUp(25.0, subject = subjectWithOrgId)
            assertEquals(1, actions.topUpCalls.size)
            assertEquals(listOf("chg_name_1", "chg_name_1"), actions.pollCalls)

            // 3. Order settles and clears -> late pending poll or late acceptance CANNOT re-pend chg_name_1.
            actions.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "settled")) }
            controller.pollCharge("chg_name_1", subjectWithOrgId)
            assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectWithOrgId.storageKey()))

            actions.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending")) }
            controller.pollCharge("chg_name_1", subjectWithOrgId)
            assertEquals("settled", controller.localChargeStatus?.status)
            assertFalse(
                coord.recordChargeAccepted(
                    "charge",
                    "25.00",
                    "chg_name_1",
                    echoedKey = "key-1",
                    subjectKey = subjectWithOrgId.storageKey(),
                    expectedKey = "key-1",
                ),
            )
            assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectKey = subjectWithOrgId.storageKey()))
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun planNameAConflictWithSubscriptionOrgIdBDoesNotMigrateAndLateErrorDoesNotOverwriteNewerOp() =
        runTest {
            // 1. billing.orgName="Org A" must NOT contaminate subscription.orgId="org-b"/orgName="Org B".
            val mixedState =
                AccountPlanUiState(
                    serverLabel = "https://a.example",
                    serverUserId = "user-1",
                    botKey = "bot-1",
                    overview =
                        AccountPlanOverview(
                            billing = BillingStateSnapshot(ok = true, orgName = "Org A"),
                            subscription =
                                SubscriptionStateSnapshot(
                                    ok = true,
                                    loggedIn = true,
                                    orgId = "org-b",
                                    orgName = "Org B",
                                ),
                        ),
                )
            val derivedSubject = mixedState.billingSubjectIdentity()
            assertEquals("org-b", derivedSubject.orgId)
            assertEquals("Org B", derivedSubject.orgName)

            // 2. Pending order under Org A (no orgId) must NOT migrate onto Org B when billing.orgName conflicts.
            val subjectANameOnly = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subjectB = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org B", botKey = "bot-1")
            val subB = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")
            val actions = FakeAccountPlanActions()
            val coord = sequentialCoordinator()
            coord.recordWriteDispatchedPending("charge", "25.00", "key-a", subjectKey = subjectANameOnly.storageKey())
            coord.recordChargeAccepted("charge", "25.00", "chg_a", "key-a", subjectKey = subjectANameOnly.storageKey())
            val controller = AccountPlanOperationController(actions, coord)
            controller.reconcileObservedSubscription(subB, subjectB, billingOrgName = "Org A")
            assertEquals("chg_a", coord.pendingChargeIdFor("charge", "25.00", subjectANameOnly.storageKey()))
            assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectB.storageKey()))
            controller.executeTopUp(25.0, subject = subjectB)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)

            // 3. Once billing/subscription agree on Org B, late error from older op must NOT overwrite newer op UI.
            controller.reconcileObservedSubscription(subB, subjectB, billingOrgName = "Org B")
            val oldPollDeferred = CompletableDeferred<Result<BillingChargeStatusResult>>()
            actions.pollResult = { id ->
                if (id == "chg_old") {
                    oldPollDeferred.await()
                } else {
                    Result.success(
                        BillingChargeStatusResult(
                            ok = false,
                            chargeId = id,
                            error = BillingEnvelopeError("stripe_unavailable", "newer op error"),
                        ),
                    )
                }
            }
            val oldPollJob = launch { controller.pollCharge("chg_old", subjectB) }
            runCurrent()
            controller.pollCharge("chg_new", subjectB)
            assertEquals("chg_new", controller.localChargeStatus?.chargeId)
            assertEquals("stripe_unavailable", controller.localBoundError?.error?.code)

            oldPollDeferred.complete(
                Result.success(
                    BillingChargeStatusResult(
                        ok = false,
                        chargeId = "chg_old",
                        error = BillingEnvelopeError("network_error", "old stale error"),
                    ),
                ),
            )
            oldPollJob.join()
            assertEquals("chg_new", controller.localChargeStatus?.chargeId)
            assertEquals("stripe_unavailable", controller.localBoundError?.error?.code)
            assertEquals("newer op error", controller.localBoundError?.error?.message)
        }

    @Test
    fun orgNameOnlyPendingWithNullSubOrgNameAndNewOrgIdBlocksDuplicateOnlyForAmbiguousTarget() =
        runTest {
            val subjectANameOnly = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subjectBFromBillingName = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org A", botKey = "bot-1")
            val otherUser = BillingSubjectIdentity("https://a.example", "user-2", "org-b", null, botKey = "bot-1")
            val subOrgBNoName = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = null)
            val subOtherUser = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = "Org B")
            val actions = FakeAccountPlanActions()
            val coord = sequentialCoordinator()
            coord.recordWriteDispatchedPending("charge", "25.00", "key-a", subjectKey = subjectANameOnly.storageKey())
            coord.recordChargeAccepted("charge", "25.00", "chg_a", "key-a", subjectKey = subjectANameOnly.storageKey())
            val controller = AccountPlanOperationController(actions, coord)

            controller.reconcileObservedSubscription(subOrgBNoName, subjectBFromBillingName, billingOrgName = "Org A")
            // Does NOT falsely migrate Org A's order onto org-b; keeps original record visible & checkable.
            assertEquals("chg_a", coord.pendingChargeIdFor("charge", "25.00", subjectANameOnly.storageKey()))
            assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectBFromBillingName.storageKey()))
            assertEquals(listOf("chg_a"), controller.ambiguousOrgNamePendingForSubject(subjectBFromBillingName).map { it.chargeId })

            // Same target ($25.00) is blocked from opening a fresh second order until reconciled.
            controller.executeTopUp(25.0, subject = subjectBFromBillingName)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)

            // Distinct amount ($50.00) is NOT blocked.
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_50", idempotencyKey = key))
            }
            actions.pollResult = { id -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending")) }
            controller.executeTopUp(50.0, subject = subjectBFromBillingName)
            assertEquals(listOf(50.0 to "key-1"), actions.topUpCalls)

            // Unrelated user (user-2) is NOT blocked even for $25.00.
            controller.reconcileObservedSubscription(subOtherUser, otherUser, billingOrgName = "Org B")
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_u2_25", idempotencyKey = key))
            }
            controller.executeTopUp(25.0, subject = otherUser)
            assertEquals(listOf(50.0 to "key-1", 25.0 to "key-2"), actions.topUpCalls)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun overlappingAutoAndManualPollOnSameChargeKeepsSettledUiAndRefreshesExactlyOnce() =
        runTest {
            val subjectA = BillingSubjectIdentity("https://a.example", "user-1", "org-a", "Org A", botKey = "bot-1")
            val subA = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-a", orgName = "Org A")
            val actions = FakeAccountPlanActions()
            val coord = sequentialCoordinator()
            coord.recordWriteDispatchedPending("charge", "25.00", "key-1", subjectKey = subjectA.storageKey())
            coord.recordChargeAccepted("charge", "25.00", "chg_same", "key-1", subjectKey = subjectA.storageKey())
            val p1Deferred = CompletableDeferred<Result<BillingChargeStatusResult>>()
            val p2Deferred = CompletableDeferred<Result<BillingChargeStatusResult>>()
            var pollSeq = 0
            actions.pollResult = {
                if (++pollSeq == 1) p1Deferred.await() else p2Deferred.await()
            }
            val controller = AccountPlanOperationController(actions, coord)
            controller.reconcileObservedSubscription(subA, subjectA)

            val autoPollP1 = launch { controller.pollCharge("chg_same", subjectA) }
            runCurrent()
            val manualPollP2 = launch { controller.pollCharge("chg_same", subjectA) }
            runCurrent()

            // P1 resolves settled first -> marks terminal, updates UI to settled, refreshes balance ONCE.
            p1Deferred.complete(Result.success(BillingChargeStatusResult(ok = true, chargeId = "chg_same", status = "settled")))
            autoPollP1.join()
            assertEquals("settled", controller.localChargeStatus?.status)
            assertEquals(1, actions.refreshCalls)
            assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectA.storageKey()))

            // P2 fails with network error afterwards -> must NOT replace settled UI or show error banner or re-refresh.
            p2Deferred.complete(Result.failure(IOException("network dropped after P1 settled")))
            manualPollP2.join()
            assertEquals("chg_same", controller.localChargeStatus?.chargeId)
            assertEquals("settled", controller.localChargeStatus?.status)
            assertNull(controller.localBoundError)
            assertEquals(1, actions.refreshCalls)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pollingAmbiguousLegacyChargeClearsLegacyKeyShieldsLateP2FailureAndUnblocksNewTopUp() =
        runTest {
            val subjectANameOnly = BillingSubjectIdentity("https://a.example", "user-1", null, "Org A", botKey = "bot-1")
            val subjectBFromBillingName = BillingSubjectIdentity("https://a.example", "user-1", "org-b", "Org A", botKey = "bot-1")
            val subOrgBNoName = SubscriptionStateSnapshot(ok = true, loggedIn = true, orgId = "org-b", orgName = null)
            val actions = FakeAccountPlanActions()
            val coord = sequentialCoordinator()
            // Legacy org-name-only pending charge chg_a plus an independent org-b pending charge on $50.00.
            coord.recordWriteDispatchedPending("charge", "25.00", "key-a", subjectKey = subjectANameOnly.storageKey())
            coord.recordChargeAccepted("charge", "25.00", "chg_a", "key-a", subjectKey = subjectANameOnly.storageKey())
            coord.recordWriteDispatchedPending("charge", "50.00", "key-b50", subjectKey = subjectBFromBillingName.storageKey())
            coord.recordChargeAccepted("charge", "50.00", "chg_b50", "key-b50", subjectKey = subjectBFromBillingName.storageKey())

            val p1Deferred = CompletableDeferred<Result<BillingChargeStatusResult>>()
            val p2Deferred = CompletableDeferred<Result<BillingChargeStatusResult>>()
            var pollSeq = 0
            actions.pollResult = { id ->
                when {
                    id == "chg_a" && ++pollSeq == 1 -> p1Deferred.await()
                    id == "chg_a" -> p2Deferred.await()
                    else -> Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = "pending"))
                }
            }
            val controller = AccountPlanOperationController(actions, coord)
            controller.reconcileObservedSubscription(subOrgBNoName, subjectBFromBillingName, billingOrgName = "Org A")

            // Before polling chg_a, $25.00 is blocked under subjectBFromBillingName.
            controller.executeTopUp(25.0, subject = subjectBFromBillingName)
            assertTrue(actions.topUpCalls.isEmpty())
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)

            // Overlapping P1 and P2 poll chg_a using the current org-b subject.
            val p1 = launch { controller.pollCharge("chg_a", subjectBFromBillingName) }
            runCurrent()
            val p2 = launch { controller.pollCharge("chg_a", subjectBFromBillingName) }
            runCurrent()

            p1Deferred.complete(Result.success(BillingChargeStatusResult(ok = true, chargeId = "chg_a", status = "settled")))
            p1.join()
            // Legacy key A is cleared (org-b's chg_b50 untouched!), UI reflects settled, and refresh runs once.
            assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectANameOnly.storageKey()))
            assertTrue(coord.isChargeTerminal("chg_a", subjectANameOnly.storageKey()))
            assertFalse(coord.isChargeTerminal("chg_a", subjectBFromBillingName.storageKey()))
            assertEquals("chg_b50", coord.pendingChargeIdFor("charge", "50.00", subjectBFromBillingName.storageKey()))
            assertEquals("settled", controller.localChargeStatus?.status)
            assertEquals(1, actions.refreshCalls)

            // Late failing P2 on chg_a is shielded by legacyKeyA's terminal mark.
            p2Deferred.complete(Result.failure(IOException("late P2 drop")))
            p2.join()
            assertEquals("chg_a", controller.localChargeStatus?.chargeId)
            assertEquals("settled", controller.localChargeStatus?.status)
            assertNull(controller.localBoundError)
            assertEquals(1, actions.refreshCalls)

            // Sequential polls started AFTER P1 settled still resolve legacyKeyA via resolvedLegacyChargeSubjectKeys.
            actions.pollResult = { Result.failure(IOException("sequential drop")) }
            controller.pollCharge("chg_a", subjectBFromBillingName)
            assertEquals("chg_a", controller.localChargeStatus?.chargeId)
            assertEquals("settled", controller.localChargeStatus?.status)
            assertNull(controller.localBoundError)
            assertEquals(1, actions.refreshCalls)

            actions.pollResult = { id ->
                val status = if (id == "chg_a") "settled" else "pending"
                Result.success(BillingChargeStatusResult(ok = true, chargeId = id, status = status))
            }
            controller.pollCharge("chg_a", subjectBFromBillingName)
            assertEquals("chg_a", controller.localChargeStatus?.chargeId)
            assertEquals("settled", controller.localChargeStatus?.status)
            assertNull(controller.localBoundError)
            assertEquals(1, actions.refreshCalls)

            // Subsequent $25.00 top-up under org-b is now unblocked and receives its own fresh charge.
            actions.topUpResult = { _, key ->
                Result.success(BillingChargeResult(ok = true, chargeId = "chg_b_new_25", idempotencyKey = key))
            }
            controller.executeTopUp(25.0, subject = subjectBFromBillingName)
            assertEquals(listOf(25.0 to "key-1"), actions.topUpCalls)
            assertEquals("chg_b_new_25", coord.pendingChargeIdFor("charge", "25.00", subjectBFromBillingName.storageKey()))
            assertEquals("chg_b_new_25", controller.localChargeStatus?.chargeId)
        }

    @Test
    fun ordinaryRefreshSubscriptionTimeoutKeepsDisplayDataButBlocksStaleQuoteUntilFreshSuccess() =
        runTest {
            val actions = FakeAccountPlanActions()
            val controller = AccountPlanOperationController(actions)
            val subjectA =
                BillingSubjectIdentity(
                    serverLabel = "srv-1",
                    serverUserId = "u-1",
                    orgId = "org-a",
                    orgName = "Org A",
                    botKey = "bot-1",
                )
            val subA =
                SubscriptionStateSnapshot(
                    ok = true,
                    loggedIn = true,
                    orgId = "org-a",
                    orgName = "Org A",
                )
            controller.reconcileObservedSubscription(subA, subjectA, billingOrgName = "Org A")
            assertFalse(controller.isSubscriptionUnverified)

            // User opens preview dialog while charge settles and triggers an ordinary refresh whose subscription call times out.
            actions.previewResult = { tier ->
                Result.success(
                    SubscriptionPreviewResult(
                        ok = true,
                        targetTierId = tier,
                        effect = "charge_now",
                    ),
                )
            }
            controller.previewTier("scale", subjectA)
            assertEquals("scale", controller.previewDialogRequestedTierId)

            actions.refreshResult = { Result.failure(IOException("subscription timeout")) }
            controller.refresh(fallbackMessage = "刷新失败", clearPriorError = false)
            // Simulate ParityWorkspaceRoutes preserving prior subscription A for display while flagging failure.
            controller.reconcileObservedSubscription(
                subA,
                subjectA,
                billingOrgName = "Org A",
                subscriptionRefreshFailed = true,
                billingRefreshFailed = true,
            )
            assertTrue(controller.isSubscriptionUnverified)
            assertTrue(controller.isBillingRefreshStale)

            // Stale quote confirmation and billing writes must be rejected until a fresh clean refresh succeeds.
            controller.executeUpgrade("scale", subject = subjectA)
            assertEquals(0, actions.upgradeCalls.size)
            assertEquals("org_identity_unverified", controller.localBoundError?.error?.code)
            assertEquals(BoundRetryAction.RetryRead(AccountPlanOperation.Refresh), controller.localBoundError?.retryAction)

            controller.executeTopUp(25.0, subject = subjectA)
            assertEquals(0, actions.topUpCalls.size)

            // billingRefreshFailed alone blocks charge & auto_reload without marking subscription unverified.
            controller.reconcileObservedSubscription(
                subA,
                subjectA,
                billingOrgName = "Org A",
                subscriptionRefreshFailed = false,
                billingRefreshFailed = true,
            )
            assertFalse(controller.isSubscriptionUnverified)
            assertTrue(controller.isBillingRefreshStale)
            controller.executeTopUp(25.0, subject = subjectA)
            assertEquals(0, actions.topUpCalls.size)
            controller.updateAutoReload(enabled = true, thresholdUsd = 10.0, topUpAmountUsd = 25.0, subject = subjectA)
            assertEquals(0, actions.autoReloadCalls.size)

            // Clean refresh reopens paid confirmation and upgrade proceeds cleanly.
            actions.refreshResult = { Result.success(Unit) }
            controller.refresh()
            controller.reconcileObservedSubscription(
                subA,
                subjectA,
                billingOrgName = "Org A",
                subscriptionRefreshFailed = false,
                billingRefreshFailed = false,
            )
            assertFalse(controller.isSubscriptionUnverified)
            assertFalse(controller.isBillingRefreshStale)
            actions.upgradeResult = { _, key ->
                Result.success(SubscriptionUpgradeResult(ok = true, status = "upgraded", targetTierName = "Scale", idempotencyKey = key))
            }
            controller.previewTier("scale", subjectA)
            controller.executeUpgrade("scale", subject = subjectA)
            assertEquals(1, actions.upgradeCalls.size)
        }
}
