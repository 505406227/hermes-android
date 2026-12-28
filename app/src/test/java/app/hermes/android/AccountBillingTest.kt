package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

class AccountBillingTest {
    private val origin = "https://hermes-account.invalid/".toHttpUrl()
    private val httpReplies = ConcurrentLinkedQueue<Pair<Int, String>>()
    private val httpRequests = CopyOnWriteArrayList<Request>()
    private val rpcCalls = CopyOnWriteArrayList<Pair<String, JSONObject>>()
    private val rpcReplies = ConcurrentLinkedQueue<JSONObject>()

    private val httpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                verifyNativeWriteGuard(request)
                httpRequests.add(request)
                val (code, body) = httpReplies.remove()
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .body(body.toResponseBody())
                    .build()
            }.build()

    private val rpcCaller =
        GatewayRpcCaller { method, params, beforeSend ->
            beforeSend()
            rpcCalls.add(method to params)
            rpcReplies.remove()
        }

    @Test
    fun all24ClosedBillingRefusalCodesMatchUpstreamBillingPolicyExactly() {
        assertEquals(24, KnownBillingRefusalCode.entries.size)

        val expected =
            mapOf(
                "auto_top_up_disabled_failures" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "cli_billing_disabled" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "consent_required" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "endpoint_unavailable" to BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
                "idempotency_conflict" to BillingRefusalPolicy(BillingRecovery.NONE),
                "idempotency_key_required" to BillingRefusalPolicy(BillingRecovery.NONE),
                "insufficient_scope" to BillingRefusalPolicy(BillingRecovery.STEP_UP, ambiguousMidPoll = true),
                "internal_error" to BillingRefusalPolicy(BillingRecovery.RETRY),
                "invalid_charge_id" to BillingRefusalPolicy(BillingRecovery.NONE),
                "invalid_request" to BillingRefusalPolicy(BillingRecovery.NONE),
                "monthly_cap_exceeded" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "network_error" to BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
                "no_payment_method" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "org_access_denied" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "preview_rejected" to BillingRefusalPolicy(BillingRecovery.NONE),
                "rate_limited" to BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
                "remote_spending_disabled" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "remote_spending_revoked" to BillingRefusalPolicy(BillingRecovery.RECONNECT, ambiguousMidPoll = true),
                "role_required" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "session_revoked" to BillingRefusalPolicy(BillingRecovery.LOGIN, ambiguousMidPoll = true),
                "stripe_unavailable" to BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
                "temporarily_unavailable" to BillingRefusalPolicy(BillingRecovery.RETRY, reuseIdempotencyKey = true),
                "upgrade_cap_exceeded" to BillingRefusalPolicy(BillingRecovery.NONE),
                "validation_failed" to BillingRefusalPolicy(BillingRecovery.NONE),
            )

        assertEquals(24, expected.size)
        for ((wire, policy) in expected) {
            assertEquals("Policy mismatch for $wire", policy, resolveBillingRefusalPolicy(wire))
        }
        // Unknown future codes fall back safely to NONE without throwing.
        assertEquals(BillingRefusalPolicy(BillingRecovery.NONE), resolveBillingRefusalPolicy("some_future_code"))
        assertEquals(BillingRefusalPolicy(BillingRecovery.NONE), resolveBillingRefusalPolicy(null))
    }

    @Test
    fun safeBillingPortalUrlAllowsHttpsAndRelativePathsAndRejectsUnsafeSchemes() {
        assertEquals(
            "https://portal.nousresearch.com/billing",
            safeBillingPortalUrl("/billing")?.toString(),
        )
        assertEquals(
            "https://checkout.stripe.com/pay/cs_test_123",
            safeBillingPortalUrl("https://checkout.stripe.com/pay/cs_test_123")?.toString(),
        )
        assertNull(safeBillingPortalUrl("http://portal.nousresearch.com/billing"))
        assertNull(safeBillingPortalUrl("javascript:alert(1)"))
        assertNull(safeBillingPortalUrl("https://user:pass@portal.nousresearch.com/billing"))
        assertNull(safeBillingPortalUrl(""))
    }

    @Test
    fun portalStatusHandlesPaidFreeTierAndSelfHosted404WithoutForcingNousLogin() =
        runBlocking {
            val client = AccountBillingClient(origin, httpClient, rpcCaller, profile = "default")

            httpReplies.add(
                200 to
                    """
                    {
                      "logged_in": true,
                      "free_tier": false,
                      "portal_url": "https://portal.nousresearch.com",
                      "inference_url": "https://inference-api.nousresearch.com/v1",
                      "provider": "nous",
                      "access_token": "must-be-stripped",
                      "features": [
                        {"label": "Web Search", "state": "via Nous Portal"},
                        {"label": "Vision", "state": "active"}
                      ]
                    }
                    """.trimIndent(),
            )
            val paid = client.fetchPortalStatus()
            assertTrue(paid.supported && paid.loggedIn && !paid.freeTier)
            assertEquals(2, paid.features.size)
            assertTrue(paid.features[0].managedByNous)
            assertFalse(paid.features[1].managedByNous)
            assertEquals("/api/portal", httpRequests.last().url.encodedPath)
            assertEquals("profile=default", httpRequests.last().url.encodedQuery)

            // Self-hosted server without Portal route returns 404 -> neutral self-hosted mode.
            httpReplies.add(404 to "not found")
            val selfHosted = client.fetchPortalStatus()
            assertFalse(selfHosted.supported)
            assertFalse(selfHosted.loggedIn)
            val overview = AccountPlanOverview(portal = selfHosted, isSelfHostedServer = true)
            assertTrue(overview.isSelfHostedWithoutNous)
        }

    @Test
    fun usageBarsBillingStateAndSubscriptionLifecycleFollowUpstreamRpcContracts() =
        runBlocking {
            val client = AccountBillingClient(origin, httpClient, rpcCaller, profile = "work")

            rpcReplies.add(
                JSONObject()
                    .put("available", true)
                    .put("plan_name", "Pro")
                    .put("renews_display", "Jan 1, 2027")
                    .put("total_spendable_display", "$42.50")
                    .put("has_topup", true)
                    .put(
                        "plan_bar",
                        JSONObject()
                            .put("kind", "plan")
                            .put("remaining_display", "$17.50")
                            .put("total_display", "$20.00")
                            .put("spent_display", "$2.50")
                            .put("pct_used", 13)
                            .put("fill_fraction", 0.875),
                    ).put(
                        "topup_bar",
                        JSONObject()
                            .put("kind", "topup")
                            .put("remaining_display", "$25.00")
                            .put("total_display", "$25.00")
                            .put("spent_display", "$0.00")
                            .put("fill_fraction", 1.0),
                    ).put(
                        "plan_usage",
                        JSONObject()
                            .put("kind", "usage_window")
                            .put(
                                "windows",
                                JSONArray().put(
                                    JSONObject()
                                        .put("label", "5h Window")
                                        .put("used_percent", 35.0)
                                        .put("resets_at", "2026-12-22T18:00:00Z"),
                                ),
                            ),
                    ),
            )
            val usage = client.fetchUsageBars()
            assertTrue(usage.available)
            assertEquals("Pro", usage.planName)
            assertEquals("$17.50", usage.planBar?.remainingDisplay)
            assertEquals(13, usage.planBar?.pctUsed)
            assertEquals("$25.00", usage.topupBar?.remainingDisplay)
            assertEquals("usage_window", usage.usageWindowKind)
            assertEquals(35.0, usage.usageWindows.single().usedPercent, 0.01)
            assertEquals("usage.bars", rpcCalls.last().first)
            assertEquals("work", rpcCalls.last().second.getString("profile"))

            rpcReplies.add(
                JSONObject()
                    .put("ok", true)
                    .put("keep_going_on_credits", true)
                    .put("remote_spending_enabled", true)
                    .put("current_month_spend_usd", 18.0)
                    .put("monthly_cap_usd", 100.0)
                    .put("payment_method", JSONObject().put("brand", "Visa").put("last4", "4242"))
                    .put("auto_reload", JSONObject().put("enabled", true).put("threshold", 5.0).put("top_up_amount", 25.0)),
            )
            val billing = client.fetchBillingState()
            assertTrue(billing.ok)
            assertEquals(true, billing.keepGoingOnCredits)
            assertEquals("4242", billing.paymentMethod?.last4)
            assertEquals(true, billing.autoReload?.enabled)
            assertEquals(0.18f, billing.monthlySpend?.capProgressFraction ?: 0f, 0.001f)
            assertEquals("billing.state", rpcCalls.last().first)

            rpcReplies.add(
                JSONObject()
                    .put("ok", true)
                    .put("current_tier_id", "tier_pro")
                    .put("current_tier_name", "Pro")
                    .put(
                        "tiers",
                        JSONArray()
                            .put(JSONObject().put("id", "tier_pro").put("name", "Pro").put("price_display", "$20/mo"))
                            .put(JSONObject().put("id", "tier_max").put("name", "Max").put("price_display", "$100/mo")),
                    ).put(
                        "pending_change",
                        JSONObject().put("kind", "downgrade").put("target_tier_name", "Starter").put("effective_at", "2027-01-01"),
                    ),
            )
            val sub = client.fetchSubscriptionState()
            assertTrue(sub.ok)
            assertEquals(2, sub.tiers.size)
            assertTrue(sub.tiers[0].isCurrent)
            assertEquals("Starter", sub.pendingChange?.targetTierName)
            assertEquals("subscription.state", rpcCalls.last().first)

            rpcReplies.add(
                JSONObject()
                    .put("ok", true)
                    .put("effect", "upgrade")
                    .put("target_tier_id", "tier_max")
                    .put("target_tier_name", "Max")
                    .put("amount_due_now_cents", 8000)
                    .put("monthly_credits_delta", "+$80"),
            )
            val preview = client.previewSubscriptionChange("tier_max")
            assertTrue(preview.ok)
            assertEquals(8000L, preview.amountDueNowCents)
            assertEquals("subscription.preview", rpcCalls.last().first)

            rpcReplies.add(
                JSONObject()
                    .put("ok", true)
                    .put("status", "requires_action")
                    .put("recovery_url", "/billing/sca/abc")
                    .put("idempotency_key", "idem-up-1"),
            )
            val upgrade = client.upgradeSubscription("tier_max", idempotencyKey = "idem-up-1")
            assertTrue(upgrade.ok)
            assertEquals("https://portal.nousresearch.com/billing/sca/abc", upgrade.recoveryUrl)
            assertEquals("idem-up-1", upgrade.idempotencyKey)
            assertEquals("subscription.upgrade", rpcCalls.last().first)

            rpcReplies.add(JSONObject().put("ok", true).put("message", "scheduled"))
            assertTrue(client.scheduleSubscriptionChange("tier_pro", cancel = false).ok)
            assertEquals("subscription.change", rpcCalls.last().first)

            rpcReplies.add(JSONObject().put("ok", true).put("message", "resumed"))
            assertTrue(client.resumeSubscription().ok)
            assertEquals("subscription.resume", rpcCalls.last().first)
        }

    @Test
    fun topUpChargePollingAutoReloadStepUpAndFreeTierMethodsWorkAndStayFailOpen() =
        runBlocking {
            val client = AccountBillingClient(origin, httpClient, rpcCaller)

            rpcReplies.add(JSONObject().put("ok", true).put("charge_id", "chg_101").put("idempotency_key", "idem-chg-1"))
            val charge = client.startTopUpCharge(25.0, idempotencyKey = "idem-chg-1")
            assertTrue(charge.ok)
            assertEquals("chg_101", charge.chargeId)
            assertEquals("billing.charge", rpcCalls.last().first)

            rpcReplies.add(JSONObject().put("ok", true).put("status", "settled").put("amount_usd", 25.0))
            val poll = client.pollChargeStatus("chg_101")
            assertEquals("settled", poll.status)
            assertEquals(25.0, poll.amountUsd ?: 0.0, 0.001)
            assertEquals("billing.charge_status", rpcCalls.last().first)

            rpcReplies.add(JSONObject().put("ok", true))
            assertTrue(client.updateAutoReload(enabled = true, thresholdUsd = 5.0, topUpAmountUsd = 20.0).ok)
            assertEquals("billing.auto_reload", rpcCalls.last().first)
            assertEquals(5.0, rpcCalls.last().second.getDouble("threshold"), 0.001)
            assertEquals(20.0, rpcCalls.last().second.getDouble("top_up_amount"), 0.001)

            rpcReplies.add(JSONObject().put("ok", true))
            assertTrue(client.updateKeepGoingOnCredits(enabled = false).ok)
            assertEquals("billing.keep_going_on_credits", rpcCalls.last().first)

            rpcReplies.add(
                JSONObject()
                    .put("ok", false)
                    .put("error", "insufficient_scope")
                    .put("message", "Step up required")
                    .put("portal_url", "/billing/consent"),
            )
            val refused = client.startTopUpCharge(10.0, idempotencyKey = "idem-fail")
            assertFalse(refused.ok)
            assertNotNull(refused.error)
            assertEquals(BillingRecovery.STEP_UP, refused.error?.policy?.recovery)
            assertTrue(refused.error?.policy?.ambiguousMidPoll == true)
            assertEquals("https://portal.nousresearch.com/billing/consent", refused.error?.portalUrl)

            rpcReplies.add(
                JSONObject()
                    .put("ok", true)
                    .put("granted", false)
                    .put("verification_uri_complete", "https://portal.nousresearch.com/device?code=ABCD-1234")
                    .put("user_code", "ABCD-1234")
                    .put("expires_in", 300),
            )
            val stepUp = client.requestBillingStepUp(sessionId = "sess-1")
            assertTrue(stepUp.ok)
            assertEquals("ABCD-1234", stepUp.userCode)
            assertEquals("billing.step_up", rpcCalls.last().first)

            rpcReplies.add(
                JSONObject()
                    .put("ok", false)
                    .put("granted", false)
                    .put("error", "session_revoked")
                    .put("message", "Login expired"),
            )
            val stepUpError = client.requestBillingStepUp(sessionId = "sess-1")
            assertFalse(stepUpError.ok)
            assertFalse(stepUpError.granted)
            assertEquals(BillingRecovery.LOGIN, stepUpError.error?.policy?.recovery)

            rpcReplies.add(JSONObject().put("active", true).put("welcome_trial", true).put("remaining_display", "$1.50"))
            val ft = client.fetchFreeTierStatus()
            assertTrue(ft.active && ft.welcomeTrial)
            assertEquals("$1.50", ft.remainingDisplay)
            assertEquals("free_tier.status", rpcCalls.last().first)

            rpcReplies.add(JSONObject().put("active", true).put("claimed", true))
            assertTrue(client.provisionFreeTier().claimed)
            assertEquals("free_tier.provision", rpcCalls.last().first)

            rpcReplies.add(JSONObject().put("ok", true))
            assertTrue(client.acknowledgeFreeTierNotice("n1").ok)
            assertEquals("free_tier.ack_notice", rpcCalls.last().first)

            rpcReplies.add(JSONObject().put("ok", true))
            assertTrue(client.claimFreeTierNudge().ok)
            assertEquals("free_tier.claim_nudge", rpcCalls.last().first)
        }

    @Test
    fun idempotencyCoordinatorReusesKeyOnlyForRetryableSameTargetAndRotatesOtherwise() {
        var seq = 0
        val coord = BillingIdempotencyCoordinator { "key-${++seq}" }

        val first = coord.keyFor("charge", "25.00")
        assertEquals("key-1", first)

        // Transient network_error -> reuseIdempotencyKey == true -> same key on retry!
        coord.recordOutcome(
            action = "charge",
            target = "25.00",
            succeeded = false,
            error = BillingEnvelopeError("network_error", "timeout"),
        )
        assertEquals("key-1", coord.keyFor("charge", "25.00"))

        // stripe_unavailable -> also keeps same key!
        coord.recordOutcome(
            action = "charge",
            target = "25.00",
            succeeded = false,
            error = BillingEnvelopeError("stripe_unavailable", "retry"),
        )
        assertEquals("key-1", coord.keyFor("charge", "25.00"))

        // Changing target amount rotates immediately to a new key.
        val changedAmount = coord.keyFor("charge", "50.00")
        assertNotEquals("key-1", changedAmount)
        assertEquals("key-2", changedAmount)

        // idempotency_conflict clears key so next call gets a fresh key.
        coord.recordOutcome(
            action = "charge",
            target = "50.00",
            succeeded = false,
            error = BillingEnvelopeError("idempotency_conflict", "conflict"),
        )
        assertEquals("key-3", coord.keyFor("charge", "50.00"))

        // Successful outcome clears key for future separate purchases.
        coord.recordOutcome(action = "charge", target = "50.00", succeeded = true, error = null)
        assertEquals("key-4", coord.keyFor("charge", "50.00"))
    }

    @Test
    fun parseSubscriptionStateFollowsUpstreamV112TierIdAndCurrentFields() {
        val json =
            JSONObject()
                .put(
                    "current",
                    JSONObject()
                        .put("tier_id", "tier_pro")
                        .put("tier_name", "Pro")
                        .put("cycle_ends_at", "2027-02-01T00:00:00Z")
                        .put("pending_downgrade_tier_name", "Starter")
                        .put("pending_downgrade_at", "2027-02-01T00:00:00Z"),
                ).put(
                    "tiers",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("tier_id", "tier_pro")
                                .put("name", "Pro")
                                .put("dollars_per_month_display", "$20")
                                .put("monthly_credits", "22")
                                .put("is_current", true)
                                .put("is_enabled", false),
                        ).put(
                            JSONObject()
                                .put("tier_id", "tier_max")
                                .put("name", "Max")
                                .put("dollars_per_month_display", "$100")
                                .put("monthly_credits", "$110")
                                .put("is_current", false)
                                .put("is_enabled", true),
                        ).put(
                            JSONObject()
                                .put("tier_id", "tier_legacy")
                                .put("name", "Legacy")
                                .put("dollars_per_month_display", "$5")
                                .put("is_current", false)
                                .put("is_enabled", false),
                        ),
                )
        val parsed = parseSubscriptionState(json)
        assertEquals("tier_pro", parsed.currentTierId)
        assertEquals("Pro", parsed.currentTierName)
        assertEquals("2027-02-01T00:00:00Z", parsed.renewsAt)
        assertEquals("downgrade", parsed.pendingChange?.kind)
        assertEquals("Starter", parsed.pendingChange?.targetTierName)
        assertEquals(listOf("tier_pro", "tier_max"), parsed.tiers.map { it.id })
        assertEquals("$20", parsed.tiers[0].priceDisplay)
        assertEquals("$22", parsed.tiers[0].monthlyCreditsDisplay)
        assertEquals("$110", parsed.tiers[1].monthlyCreditsDisplay)

        val cancelJson =
            JSONObject()
                .put(
                    "current",
                    JSONObject()
                        .put("tier_id", "tier_pro")
                        .put("cancel_at_period_end", true)
                        .put("cancellation_effective_at", "2027-03-01T00:00:00Z"),
                )
        val cancelled = parseSubscriptionState(cancelJson)
        assertEquals("cancellation", cancelled.pendingChange?.kind)
        assertEquals("2027-03-01T00:00:00Z", cancelled.pendingChange?.effectiveAt)
    }

    @Test
    fun parseBillingStateReadsReloadToUsdAndUpdateAutoReloadAlwaysSendsRequiredAmounts() =
        runBlocking {
            val stateJson =
                JSONObject()
                    .put("ok", true)
                    .put(
                        "auto_reload",
                        JSONObject()
                            .put("enabled", true)
                            .put("threshold_usd", "10.00")
                            .put("reload_to_usd", "60.00"),
                    )
            val parsed = parseBillingState(stateJson)
            assertEquals(true, parsed.autoReload?.enabled)
            assertEquals(10.0, parsed.autoReload?.thresholdUsd ?: -1.0, 0.001)
            assertEquals(60.0, parsed.autoReload?.topUpAmountUsd ?: -1.0, 0.001)

            val client = AccountBillingClient(origin, httpClient, rpcCaller)
            rpcReplies.add(JSONObject().put("ok", true))
            assertTrue(client.updateAutoReload(enabled = false, thresholdUsd = 10.0, topUpAmountUsd = 60.0).ok)
            assertEquals(false, rpcCalls.last().second.getBoolean("enabled"))
            assertEquals(10.0, rpcCalls.last().second.getDouble("threshold"), 0.001)
            assertEquals(60.0, rpcCalls.last().second.getDouble("top_up_amount"), 0.001)

            rpcReplies.add(JSONObject().put("ok", true))
            assertTrue(client.updateAutoReload(enabled = false, thresholdUsd = null, topUpAmountUsd = null).ok)
            assertEquals(false, rpcCalls.last().second.getBoolean("enabled"))
            assertEquals(0.0, rpcCalls.last().second.getDouble("threshold"), 0.001)
            assertEquals(0.0, rpcCalls.last().second.getDouble("top_up_amount"), 0.001)

            var rejected = false
            try {
                client.updateAutoReload(enabled = true, thresholdUsd = 20.0, topUpAmountUsd = 20.0)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
        }

    @Test
    fun idempotencyCoordinatorPreservesKeyOnAmbiguousOutcomesAndTracksVerification() {
        var seq = 0
        val coord = BillingIdempotencyCoordinator { "key-${++seq}" }
        assertEquals("key-1", coord.keyFor("charge", "25.00"))

        for (code in listOf("insufficient_scope", "session_revoked", "remote_spending_revoked")) {
            coord.recordOutcome(
                action = "charge",
                target = "25.00",
                succeeded = false,
                error = BillingEnvelopeError(code, "ambiguous"),
            )
            assertTrue(coord.hasPendingVerification)
            assertEquals("key-1", coord.pendingVerificationKeyFor("charge", "25.00"))
            assertEquals("key-1", coord.keyFor("charge", "25.00"))
        }

        coord.recordOutcome(
            action = "charge",
            target = "25.00",
            succeeded = false,
            error = BillingEnvelopeError("network_error", "dropped"),
            ambiguous = true,
        )
        assertTrue(coord.hasPendingVerification)
        assertEquals("key-1", coord.keyFor("charge", "25.00"))

        coord.markReconciled()
        assertFalse(coord.hasPendingVerification)
        assertNull(coord.pendingVerificationKeyFor("charge", "25.00"))
        assertEquals("key-1", coord.keyFor("charge", "25.00"))
    }
}
