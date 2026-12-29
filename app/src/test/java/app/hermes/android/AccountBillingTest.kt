package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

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
                "endpoint_unavailable" to BillingRefusalPolicy(BillingRecovery.RETRY, ambiguousMidPoll = true, reuseIdempotencyKey = true),
                "idempotency_conflict" to BillingRefusalPolicy(BillingRecovery.NONE),
                "idempotency_key_required" to BillingRefusalPolicy(BillingRecovery.NONE),
                "insufficient_scope" to BillingRefusalPolicy(BillingRecovery.STEP_UP, ambiguousMidPoll = true),
                "internal_error" to BillingRefusalPolicy(BillingRecovery.RETRY),
                "invalid_charge_id" to BillingRefusalPolicy(BillingRecovery.NONE),
                "invalid_request" to BillingRefusalPolicy(BillingRecovery.NONE),
                "monthly_cap_exceeded" to BillingRefusalPolicy(BillingRecovery.PORTAL),
                "network_error" to BillingRefusalPolicy(BillingRecovery.RETRY, ambiguousMidPoll = true, reuseIdempotencyKey = true),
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

            var receivedVerification: BillingStepUpVerification? = null
            var stepUpCallerParams: JSONObject? = null
            val stepUpCaller =
                BillingStepUpCaller { params, onVerification, beforeSend ->
                    beforeSend()
                    stepUpCallerParams = params
                    onVerification(
                        BillingStepUpVerification(
                            verificationUrl = "https://portal.nousresearch.com/device?code=ABCD-1234",
                            userCode = "ABCD-1234",
                        ),
                    )
                    JSONObject().put("ok", true).put("granted", true)
                }
            val stepUpClient = AccountBillingClient(origin, httpClient, rpcCaller, profile = "work", stepUpCaller = stepUpCaller)
            val stepUp =
                stepUpClient.requestBillingStepUp(
                    onVerification = { receivedVerification = it },
                )
            assertTrue(stepUp.ok)
            assertTrue(stepUp.granted)
            assertNotNull(stepUpCallerParams)
            assertEquals("work", stepUpCallerParams!!.getString("profile"))
            assertFalse(stepUpCallerParams!!.has("session_id"))
            assertEquals("ABCD-1234", receivedVerification?.userCode)
            assertEquals("https://portal.nousresearch.com/device?code=ABCD-1234", receivedVerification?.verificationUrl)
            assertFalse(receivedVerification.toString().contains("ABCD-1234"))
            assertFalse(receivedVerification.toString().contains("portal.nousresearch.com"))
            assertFalse(stepUp.toString().contains("ABCD-1234"))

            val stepUpErrorCaller =
                BillingStepUpCaller { params, _, beforeSend ->
                    beforeSend()
                    assertFalse(params.has("session_id"))
                    JSONObject()
                        .put("ok", false)
                        .put("granted", false)
                        .put("error", "session_revoked")
                        .put("message", "Login expired")
                }
            val stepUpErrorClient = AccountBillingClient(origin, httpClient, rpcCaller, stepUpCaller = stepUpErrorCaller)
            val stepUpError = stepUpErrorClient.requestBillingStepUp()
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
        val coord = BillingIdempotencyCoordinator(keyGenerator = { "key-${++seq}" })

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
        val coord = BillingIdempotencyCoordinator(keyGenerator = { "key-${++seq}" })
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

        coord.recordChargeAccepted("charge", "25.00", "chg_amb", "key-1")
        assertTrue(coord.hasPendingVerification)
        assertEquals("chg_amb", coord.pendingChargeIdFor("charge", "25.00"))
        assertEquals("key-1", coord.keyFor("charge", "25.00"))

        coord.recordChargeTerminal("chg_amb")
        assertFalse(coord.hasPendingVerification)
        assertNull(coord.pendingVerificationKeyFor("charge", "25.00"))
        assertNull(coord.pendingChargeIdFor("charge", "25.00"))
        assertEquals("key-2", coord.keyFor("charge", "25.00"))
    }

    @Test
    fun parseBillingStepUpVerificationAcceptsSafeHttpsAndRejectsUnsafeUrlsAndControlChars() {
        val valid =
            parseBillingStepUpVerification(
                JSONObject()
                    .put("verification_url", "https://portal.nousresearch.com/device?code=WXYZ-9876")
                    .put("user_code", "WXYZ-9876"),
            )
        assertNotNull(valid)
        assertEquals("WXYZ-9876", valid?.userCode)
        assertEquals("BillingStepUpVerification(redacted)", valid.toString())

        assertNull(parseBillingStepUpVerification(JSONObject().put("verification_url", "http://portal.nousresearch.com/device")))
        assertNull(parseBillingStepUpVerification(JSONObject().put("verification_url", "javascript:alert(1)")))
        assertNull(parseBillingStepUpVerification(JSONObject().put("verification_url", "https://user:pass@portal.nousresearch.com/device")))

        val badCode =
            parseBillingStepUpVerification(
                JSONObject()
                    .put("verification_url", "https://portal.nousresearch.com/device")
                    .put("user_code", "BAD\nCODE"),
            )
        assertNotNull(badCode)
        assertNull(badCode?.userCode)

        val finalReply =
            parseBillingStepUp(
                JSONObject()
                    .put("ok", true)
                    .put("granted", true)
                    .put("verification_url", "https://portal.nousresearch.com/should-ignore")
                    .put("user_code", "IGNORED"),
            )
        assertTrue(finalReply.ok && finalReply.granted)
        assertFalse(finalReply.toString().contains("IGNORED"))
        assertFalse(finalReply.toString().contains("should-ignore"))
    }

    @Test
    fun parseBillingStateHandlesLinkWithoutLast4CardFallbackAndNullWithoutFalseNoPaymentMethod() {
        val linkWithEmail =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put(
                        "payment_method",
                        JSONObject()
                            .put("kind", "link")
                            .put("email", "ada@example.com")
                            .put("resolved_via", "customerDefault"),
                    ).put("card", JSONObject.NULL),
            )
        assertTrue(linkWithEmail.paymentMethod?.hasPaymentMethod == true)
        assertEquals(BillingPaymentMethodKind.LINK, linkWithEmail.paymentMethod?.kind)
        assertNull(linkWithEmail.paymentMethod?.last4)
        assertEquals("ada@example.com", linkWithEmail.paymentMethod?.email)
        assertEquals("customerDefault", linkWithEmail.paymentMethod?.resolvedVia)

        val linkWithoutEmail =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put("payment_method", JSONObject().put("kind", "link").put("email", JSONObject.NULL)),
            )
        assertTrue(linkWithoutEmail.paymentMethod?.hasPaymentMethod == true)
        assertEquals(BillingPaymentMethodKind.LINK, linkWithoutEmail.paymentMethod?.kind)
        assertNull(linkWithoutEmail.paymentMethod?.email)

        val cardFallbackLink =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put(
                        "card",
                        JSONObject()
                            .put("brand", "Link")
                            .put("last4", "")
                            .put("masked", "Link")
                            .put("display", "Link"),
                    ),
            )
        assertTrue(cardFallbackLink.paymentMethod?.hasPaymentMethod == true)
        assertEquals(BillingPaymentMethodKind.LINK, cardFallbackLink.paymentMethod?.kind)
        assertEquals("Link", cardFallbackLink.paymentMethod?.display)

        val cardWithWallet =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put(
                        "payment_method",
                        JSONObject()
                            .put("kind", "card")
                            .put("brand", "visa")
                            .put("last4", "4242")
                            .put("wallet", "apple_pay")
                            .put("resolved_via", "subPin"),
                    ),
            )
        assertTrue(cardWithWallet.paymentMethod?.hasPaymentMethod == true)
        assertEquals(BillingPaymentMethodKind.CARD, cardWithWallet.paymentMethod?.kind)
        assertEquals("apple_pay", cardWithWallet.paymentMethod?.wallet)
        assertEquals("subPin", cardWithWallet.paymentMethod?.resolvedVia)

        val unknownMethod =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put(
                        "payment_method",
                        JSONObject()
                            .put("kind", "unknown")
                            .put("raw_kind", "sepa_debit"),
                    ),
            )
        assertTrue(unknownMethod.paymentMethod?.hasPaymentMethod == true)
        assertEquals(BillingPaymentMethodKind.UNKNOWN, unknownMethod.paymentMethod?.kind)
        assertEquals("sepa_debit", unknownMethod.paymentMethod?.rawKind)

        val absentMethod =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put("payment_method", JSONObject.NULL)
                    .put("card", JSONObject.NULL),
            )
        assertNull(absentMethod.paymentMethod)
    }

    @Test
    fun parseBillingStateReadsCanChargeFreeTierMonthlyCapLimitsAndPresets() {
        val fullPayload =
            JSONObject()
                .put("ok", true)
                .put("logged_in", true)
                .put("free_tier_account", false)
                .put("org_name", "Acme Labs")
                .put("org_slug", "acme")
                .put("role", "admin")
                .put("is_admin", true)
                .put("can_change_plan", true)
                .put("can_charge", true)
                .put("cli_billing_enabled", true)
                .put("balance_usd", "142.5")
                .put("balance_display", "$142.50")
                .put("charge_presets", JSONArray().put("100").put("250").put("100"))
                .put("charge_presets_display", JSONArray().put("$100").put("$250"))
                .put("min_usd", "10")
                .put("max_usd", "500")
                .put(
                    "monthly_cap",
                    JSONObject()
                        .put("limit_usd", "1000")
                        .put("limit_display", "$1,000")
                        .put("spent_this_month_usd", "180")
                        .put("spent_display", "$180")
                        .put("is_default_ceiling", true),
                )
        val parsed = parseBillingState(fullPayload)
        assertEquals(true, parsed.loggedIn)
        assertFalse(parsed.freeTierAccount)
        assertEquals("Acme Labs", parsed.orgName)
        assertEquals("acme", parsed.orgSlug)
        assertEquals("admin", parsed.role)
        assertEquals(true, parsed.isAdmin)
        assertEquals(true, parsed.canChangePlan)
        assertEquals(true, parsed.canCharge)
        assertEquals(true, parsed.cliBillingEnabled)
        assertTrue(parsed.remoteSpendingEnabled)
        assertEquals(142.5, parsed.balanceUsd ?: 0.0, 0.001)
        assertEquals("$142.50", parsed.balanceDisplay)
        assertEquals(listOf(100.0, 250.0), parsed.chargePresetsUsd)
        assertEquals(listOf("$100", "$250"), parsed.chargePresetsDisplay)
        assertEquals(10.0, parsed.minChargeUsd ?: 0.0, 0.001)
        assertEquals(500.0, parsed.maxChargeUsd ?: 0.0, 0.001)
        assertEquals(0.18f, parsed.monthlySpend?.capProgressFraction ?: 0f, 0.001f)
        assertEquals(true, parsed.monthlySpend?.isDefaultCeiling)
        assertEquals("$1,000", parsed.monthlySpend?.limitDisplay)
        assertEquals("$180", parsed.monthlySpend?.spentDisplay)

        val freeTierState =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put("logged_in", false)
                    .put("free_tier_account", true)
                    .put("free_tier_model", "hermes-guest"),
            )
        val overview = AccountPlanOverview(billing = freeTierState, isSelfHostedServer = true)
        assertTrue(overview.isFreeTierAccount)
        assertFalse(overview.isNousLoggedIn)
        assertFalse(overview.isSelfHostedWithoutNous)
        assertEquals("hermes-guest", freeTierState.freeTierModel)
    }

    @Test
    fun parseSubscriptionStateReadsTopLevelRoleContextAndAdminFlags() {
        val sub =
            parseSubscriptionState(
                JSONObject()
                    .put("ok", true)
                    .put("logged_in", true)
                    .put("is_admin", false)
                    .put("can_change_plan", false)
                    .put("paid_plan", true)
                    .put("org_name", "Team Org")
                    .put("org_id", "org_42")
                    .put("role", "member")
                    .put("context", "team"),
            )
        assertEquals(true, sub.loggedIn)
        assertEquals(false, sub.isAdmin)
        assertEquals(false, sub.canChangePlan)
        assertEquals(true, sub.paidPlan)
        assertEquals("Team Org", sub.orgName)
        assertEquals("org_42", sub.orgId)
        assertEquals("member", sub.role)
        assertEquals("team", sub.context)
        assertNull(sub.cancelAtPeriodEnd)
        assertNull(sub.hasPendingDowngrade)

        val explicitCleared =
            parseSubscriptionState(
                JSONObject()
                    .put("ok", true)
                    .put("logged_in", true)
                    .put("org_id", "org_42")
                    .put(
                        "current",
                        JSONObject()
                            .put("tier_id", "tier_pro")
                            .put("cancel_at_period_end", false)
                            .put("pending_downgrade_tier_name", JSONObject.NULL),
                    ),
            )
        assertEquals(false, explicitCleared.cancelAtPeriodEnd)
        assertEquals(false, explicitCleared.hasPendingDowngrade)

        val bothCancelAndDowngrade =
            parseSubscriptionState(
                JSONObject()
                    .put("ok", true)
                    .put("logged_in", true)
                    .put(
                        "current",
                        JSONObject()
                            .put("tier_id", "tier_pro")
                            .put("cancel_at_period_end", true)
                            .put("pending_downgrade_tier_name", "Starter"),
                    ),
            )
        assertEquals(true, bothCancelAndDowngrade.cancelAtPeriodEnd)
        assertEquals(true, bothCancelAndDowngrade.hasPendingDowngrade)
    }

    @Test
    fun parseBillingEnvelopeErrorReadsStringAndNumericRetryAfterAndHonestCopy() {
        val numeric =
            parseBillingEnvelopeError(
                JSONObject().put("ok", false).put("error", "rate_limited").put("retry_after", 12.5),
            )
        assertEquals(12.5, numeric?.retryAfterSeconds ?: 0.0, 0.001)

        val stringRetry =
            parseBillingEnvelopeError(
                JSONObject().put("ok", false).put("error", "temporarily_unavailable").put("retry_after", "30"),
            )
        assertEquals(30.0, stringRetry?.retryAfterSeconds ?: 0.0, 0.001)

        val networkMsg = defaultBillingErrorMessage("network_error")
        assertTrue(networkMsg.contains("无法确认是否扣款"))
        assertFalse(networkMsg.contains("不会重复扣款"))

        val transientMsg = defaultBillingErrorMessage("stripe_unavailable")
        assertTrue(transientMsg.contains("原请求重试"))

        val revokedMsg = defaultBillingErrorMessage("remote_spending_revoked")
        assertTrue(revokedMsg.contains("Nous 授权页"))
        assertFalse(revokedMsg.contains("重新连接服务器"))
    }

    @Test
    fun idempotencyCoordinatorTracksChargeIdBlocksFreshKeyAndIsolatesIndependentTargets() {
        var seq = 0
        val coord = BillingIdempotencyCoordinator(keyGenerator = { "key-${++seq}" })

        assertEquals("key-1", coord.keyFor("charge", "25.00"))
        coord.recordChargeAccepted("charge", "25.00", "chg_1", "key-1")
        assertEquals("chg_1", coord.pendingChargeIdFor("charge", "25.00"))
        assertTrue(coord.hasPendingVerification)
        assertEquals("key-1", coord.keyFor("charge", "25.00"))
        assertFalse(coord.discardUnconfirmedWithoutChargeId("charge", "25.00"))
        assertEquals("chg_1", coord.pendingChargeIdFor("charge", "25.00"))

        assertEquals("key-2", coord.keyFor("charge", "50.00"))
        assertEquals("chg_1", coord.pendingChargeIdFor("charge", "25.00"))
        assertEquals("key-1", coord.pendingVerificationKeyFor("charge", "25.00"))

        coord.recordUpgradeRequiresAction("tier_max", "key-up")
        assertEquals("key-up", coord.pendingVerificationKeyFor("upgrade", "tier_max"))
        coord.recordUpgradeVerified("tier_max")
        assertNull(coord.pendingVerificationKeyFor("upgrade", "tier_max"))
        assertEquals("chg_1", coord.pendingChargeIdFor("charge", "25.00"))

        coord.recordChargeTerminal("chg_1")
        assertNull(coord.pendingChargeIdFor("charge", "25.00"))
        assertEquals("key-3", coord.keyFor("charge", "25.00"))
        assertEquals("key-2", coord.keyFor("charge", "50.00"))
    }

    @Test
    fun parsePaymentMethodHonorsExplicitFalseAndBillingLoggedOutOverridesPortalLoggedIn() {
        val disabledLink =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put(
                        "payment_method",
                        JSONObject()
                            .put("kind", "link")
                            .put("has_payment_method", false)
                            .put("email", "ada@example.com"),
                    ),
            )
        assertEquals(false, disabledLink.paymentMethod?.hasPaymentMethod)
        assertEquals(BillingPaymentMethodKind.NONE, disabledLink.paymentMethod?.kind)
        assertNull(disabledLink.paymentMethod?.email)

        val disabledUnknown =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put(
                        "payment_method",
                        JSONObject()
                            .put("kind", "unknown")
                            .put("raw_kind", "sepa_debit")
                            .put("has_payment_method", false),
                    ),
            )
        assertEquals(false, disabledUnknown.paymentMethod?.hasPaymentMethod)
        assertEquals(BillingPaymentMethodKind.NONE, disabledUnknown.paymentMethod?.kind)

        val overviewBillingLoggedOut =
            AccountPlanOverview(
                portal = PortalAccountStatus(supported = true, loggedIn = true),
                billing = BillingStateSnapshot(ok = true, loggedIn = false),
                subscription = SubscriptionStateSnapshot(ok = true, loggedIn = true),
                isSelfHostedServer = true,
            )
        assertFalse(overviewBillingLoggedOut.isNousLoggedIn)
        assertTrue(overviewBillingLoggedOut.isSelfHostedWithoutNous)
    }

    @Test
    fun parityToolsAllowsBillingStepUpWithoutSessionIdAndRejectsSessionId() {
        val access = NativeWorkspaceAccess.ParityTools("default")
        assertTrue(access.allows("billing.step_up", JSONObject()))
        assertFalse(access.allows("billing.step_up", JSONObject().put("session_id", "sess-1")))
    }

    @Test
    fun nativeGatewayStepUpDeliversSeparateVerificationFrameDropsUnsafeAndInvalidatesOnCancelTimeoutRevoke() {
        val loopback = InetAddress.getLoopbackAddress()
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .proxy(Proxy.NO_PROXY)
                .protocols(listOf(Protocol.HTTP_1_1))
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                    },
                ).build()
        val stepUpCalls = Channel<Pair<WebSocket, JSONObject>>(Channel.UNLIMITED)
        val sockets = CopyOnWriteArrayList<WebSocket>()
        val ticketSeq = AtomicInteger(0)
        val closedSockets = CopyOnWriteArrayList<WebSocket>()
        val socketCount = AtomicInteger(0)

        fun newPeer(): WebSocketListener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    sockets.add(webSocket)
                    socketCount.incrementAndGet()
                    webSocket.send(
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("method", "event")
                            .put(
                                "params",
                                JSONObject()
                                    .put("type", "gateway.ready")
                                    .put("payload", JSONObject().put("protocol_version", 1)),
                            ).toString(),
                    )
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    val frame = JSONObject(text)
                    val id = frame.optLong("id", -1L)
                    when (frame.optString("method")) {
                        "client.hello" ->
                            webSocket.send(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", id)
                                    .put("result", JSONObject().put("ok", true))
                                    .toString(),
                            )
                        "billing.step_up" -> stepUpCalls.trySend(webSocket to frame)
                    }
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    closedSockets.add(webSocket)
                }

                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    webSocket.close(code, reason)
                }
            }

        fun sendVerificationEvent(
            ws: WebSocket,
            profile: String = "default",
            sessionId: String? = "",
            url: String = "https://portal.nousresearch.com/device?code=ABCD-1234",
            userCode: String = "ABCD-1234",
        ) {
            val params =
                JSONObject()
                    .put("type", "billing.step_up.verification")
                    .put("profile", profile)
                    .put(
                        "payload",
                        JSONObject()
                            .put("verification_url", url)
                            .put("user_code", userCode),
                    )
            if (sessionId != null) params.put("session_id", sessionId)
            ws.send(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "event")
                    .put("params", params)
                    .toString(),
            )
        }

        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return if (path.endsWith("/ws-ticket")) {
                        val n = ticketSeq.incrementAndGet()
                        MockResponse().setBody("""{"ticket":"local_stepup_$n","ttl_seconds":30}""")
                    } else {
                        MockResponse()
                            .setHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                            .withWebSocketUpgrade(newPeer())
                    }
                }
            }
        server.useHttps(serverKeys.sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.start(loopback, 0)
        val base =
            server
                .url("/")
                .newBuilder()
                .host("localhost")
                .build()
        val root = NativeGateway(base, client, 4_000, 4_000) { "test-account" }
        try {
            runBlocking {
                withTimeout(15_000L) {
                    // 1. Happy path: separate verification frame arrives BEFORE final reply + redacted toString.
                    val verifications = CopyOnWriteArrayList<BillingStepUpVerification>()
                    val firstArrived = CompletableDeferred<Unit>()
                    val call1 =
                        async(Dispatchers.IO) {
                            root.callBillingStepUp(
                                profile = "default",
                                onVerification = {
                                    verifications.add(it)
                                    firstArrived.complete(Unit)
                                },
                                timeoutMillis = 5_000L,
                            )
                        }
                    val (ws1, req1) = stepUpCalls.receive()
                    assertEquals("billing.step_up", req1.getString("method"))
                    val params1 = req1.getJSONObject("params")
                    assertEquals("default", params1.getString("profile"))
                    assertFalse(params1.has("session_id"))

                    // Cross-profile, non-empty session_id, and unsafe URLs must be dropped silently.
                    sendVerificationEvent(ws1, profile = "other")
                    sendVerificationEvent(ws1, sessionId = "sess-9")
                    sendVerificationEvent(ws1, url = "http://portal.nousresearch.com/device")
                    sendVerificationEvent(ws1, url = "javascript:alert(1)")
                    sendVerificationEvent(ws1, url = "https://user:pass@portal.nousresearch.com/device")
                    // Valid separate frame MUST arrive BEFORE final RPC reply.
                    sendVerificationEvent(ws1)
                    firstArrived.await()
                    assertFalse(call1.isCompleted)
                    assertEquals(1, verifications.size)
                    val v = verifications.single()
                    assertEquals("ABCD-1234", v.userCode)
                    assertFalse(v.toString().contains("ABCD-1234"))
                    assertFalse(v.toString().contains("portal.nousresearch.com"))

                    // Complete RPC 1; late verification afterward must be dropped.
                    ws1.send(
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", req1.getLong("id"))
                            .put("result", JSONObject().put("ok", true).put("granted", true))
                            .toString(),
                    )
                    val reply1 = call1.await()
                    assertTrue(reply1.getBoolean("granted"))
                    sendVerificationEvent(ws1, userCode = "LATE-1111")
                    assertEquals(1, verifications.size)

                    // 2. #1113 isolation: open ordinary chat socket, cancel step-up A before prompt, retry B.
                    val chatHandle = root.withProfile("default").open(receivePrompts = false)
                    try {
                        val chatWs = sockets.last()
                        val seenA = CopyOnWriteArrayList<BillingStepUpVerification>()
                        val callA =
                            async(Dispatchers.IO) {
                                root.callBillingStepUp(
                                    profile = "default",
                                    onVerification = { seenA.add(it) },
                                    timeoutMillis = 5_000L,
                                )
                            }
                        val (wsA, _) = stepUpCalls.receive()
                        assertNotEquals(chatWs, wsA)
                        callA.cancel(CancellationException("cancelled A"))
                        runCatching { callA.await() }

                        val seenB = CopyOnWriteArrayList<BillingStepUpVerification>()
                        val bArrived = CompletableDeferred<Unit>()
                        val callB =
                            async(Dispatchers.IO) {
                                root.callBillingStepUp(
                                    profile = "default",
                                    onVerification = {
                                        seenB.add(it)
                                        bArrived.complete(Unit)
                                    },
                                    timeoutMillis = 5_000L,
                                )
                            }
                        val (wsB, reqB) = stepUpCalls.receive()
                        assertNotEquals(wsA, wsB)
                        assertNotEquals(chatWs, wsB)
                        // Late A prompt on closed wsA or unsolicited on chatWs must NOT leak into B.
                        sendVerificationEvent(wsA, userCode = "A-LATE-0001")
                        sendVerificationEvent(chatWs, userCode = "CHAT-UNSOL")
                        sendVerificationEvent(wsB, userCode = "B-OWN-0002")
                        bArrived.await()
                        assertTrue(seenA.isEmpty())
                        assertEquals(listOf("B-OWN-0002"), seenB.map { it.userCode })
                        wsB.send(
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", reqB.getLong("id"))
                                .put("result", JSONObject().put("ok", true).put("granted", true))
                                .toString(),
                        )
                        assertTrue(callB.await().getBoolean("granted"))
                        assertFalse(chatHandle.ended.isCompleted)
                    } finally {
                        chatHandle.close()
                    }

                    // 3. Cancel drops late verification on dedicated socket.
                    val cancelSeen = CopyOnWriteArrayList<BillingStepUpVerification>()
                    val cancelReady = CompletableDeferred<Unit>()
                    val call2 =
                        async(Dispatchers.IO) {
                            root.callBillingStepUp(
                                profile = "default",
                                onVerification = {
                                    cancelSeen.add(it)
                                    cancelReady.complete(Unit)
                                },
                                timeoutMillis = 5_000L,
                            )
                        }
                    val (wsCancel, _) = stepUpCalls.receive()
                    sendVerificationEvent(wsCancel, userCode = "CANC-0001")
                    cancelReady.await()
                    call2.cancel(CancellationException("cancelled"))
                    runCatching { call2.await() }
                    sendVerificationEvent(wsCancel, userCode = "CANC-LATE")
                    kotlinx.coroutines.delay(50L)
                    assertEquals(1, cancelSeen.size)

                    // 4. Timeout drops late verification.
                    val timeoutSeen = CopyOnWriteArrayList<BillingStepUpVerification>()
                    val timeoutJob =
                        async(Dispatchers.IO) {
                            runCatching {
                                root.callBillingStepUp(
                                    profile = "default",
                                    onVerification = { timeoutSeen.add(it) },
                                    timeoutMillis = 80L,
                                )
                            }.exceptionOrNull()
                        }
                    val (wsTimeout, _) = stepUpCalls.receive()
                    assertTrue(timeoutJob.await() is ApiException)
                    sendVerificationEvent(wsTimeout, userCode = "TIME-LATE")
                    kotlinx.coroutines.delay(50L)
                    assertTrue(timeoutSeen.isEmpty())

                    // 5. Account revocation drops late verification.
                    val revokeSeen = CopyOnWriteArrayList<BillingStepUpVerification>()
                    val call4 =
                        async(Dispatchers.IO) {
                            runCatching {
                                root.callBillingStepUp(
                                    profile = "default",
                                    onVerification = { revokeSeen.add(it) },
                                    timeoutMillis = 5_000L,
                                )
                            }.exceptionOrNull()
                        }
                    val (wsRevoke, _) = stepUpCalls.receive()
                    root.invalidateAuthentication()
                    val revokeError = call4.await()
                    assertTrue(revokeError is ApiException)
                    assertEquals(nativeAuthenticationChanged().message, revokeError?.message)
                    sendVerificationEvent(wsRevoke, userCode = "REVK-LATE")
                    kotlinx.coroutines.delay(50L)
                    assertTrue(revokeSeen.isEmpty())
                }
            }
        } finally {
            runCatching { root.invalidateAuthentication() }
            runCatching { server.shutdown() }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun inFlightPendingWriteSurvivesSnapshotRoundTripWithoutSecretsAndClearsOnRetryableOrDefinitiveRefusal() {
        val snapshots = mutableListOf<String>()
        val coord =
            BillingIdempotencyCoordinator(
                keyGenerator = { "fresh-should-not-mint" },
                onChanged = { snapshots.add(it) },
            )
        coord.recordWriteDispatchedPending("charge", "25.00", "key-in-flight", subjectKey = "subj-a")
        coord.recordWriteDispatchedPending("upgrade", "tier_max", "key-up-1", subjectKey = "subj-a")

        val encoded = snapshots.last()
        assertTrue(encoded.contains("IN_FLIGHT_UNCONFIRMED"))
        assertFalse(encoded.contains("verification_url"))
        assertFalse(encoded.contains("user_code"))
        assertFalse(encoded.contains("charge_id"))

        val restored = BillingIdempotencyCoordinator(keyGenerator = { "should-not-mint" })
        restored.restorePendingSnapshot(encoded)
        assertTrue(restored.hasPendingVerification)
        assertEquals(listOf("charge", "upgrade"), restored.pendingUnconfirmedWritesFor("subj-a").map { it.action })
        assertTrue(restored.pendingUnconfirmedWritesFor("subj-b").isEmpty())
        assertEquals("key-in-flight", restored.keyFor("charge", "25.00", subjectKey = "subj-a"))
        assertEquals("key-up-1", restored.keyFor("upgrade", "tier_max", subjectKey = "subj-a"))

        // Tracked charge with chargeId must not be downgraded by recordWriteDispatchedPending.
        coord.recordChargeAccepted("charge", "25.00", "chg_keep", "key-in-flight", subjectKey = "subj-a")
        coord.recordWriteDispatchedPending("charge", "25.00", "other-key", subjectKey = "subj-a")
        assertEquals("chg_keep", coord.pendingChargeIdFor("charge", "25.00", subjectKey = "subj-a"))

        // Retryable refusal drops IN_FLIGHT_UNCONFIRMED from persisted snapshot while keeping key in memory.
        val retrySnapshots = mutableListOf<String>()
        val retryCoord = BillingIdempotencyCoordinator(keyGenerator = { "unused" }, onChanged = { retrySnapshots.add(it) })
        retryCoord.recordWriteDispatchedPending("charge", "10.00", "key-retry", subjectKey = "subj-a")
        assertTrue(retrySnapshots.last().contains("IN_FLIGHT_UNCONFIRMED"))
        retryCoord.recordOutcome(
            action = "charge",
            target = "10.00",
            succeeded = false,
            error = BillingEnvelopeError("stripe_unavailable", "temp"),
            subjectKey = "subj-a",
        )
        assertEquals("[]", retrySnapshots.last())
        assertFalse(retryCoord.hasPendingVerification)
        assertEquals("key-retry", retryCoord.keyFor("charge", "10.00", subjectKey = "subj-a"))

        // Definitive refusal clears both persisted snapshot and in-memory key.
        retryCoord.recordWriteDispatchedPending("upgrade", "tier_max", "key-up-del", subjectKey = "subj-a")
        retryCoord.recordOutcome(
            action = "upgrade",
            target = "tier_max",
            succeeded = false,
            error = BillingEnvelopeError("idempotency_conflict", "conflict"),
            subjectKey = "subj-a",
        )
        assertEquals("[]", retrySnapshots.last())
        assertEquals("unused", retryCoord.keyFor("upgrade", "tier_max", subjectKey = "subj-a"))
    }

    @Test
    fun parseUsageModelParsesPlanUsageGaugesLeftFractionAndMillisecondResetsAt() {
        val resetMs = 1_766_426_400_000L
        val resetMsStr = 1_766_512_800_000L
        val json =
            JSONObject()
                .put("available", false)
                .put(
                    "plan_usage",
                    JSONObject()
                        .put("kind", "usage_window")
                        .put(
                            "gauges",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("label", "5h Window")
                                        .put("left_fraction", 0.65)
                                        .put("resets_at_ms", resetMs),
                                ).put(
                                    JSONObject()
                                        .put("label", "7d Window")
                                        .put("left_fraction", 1.2)
                                        .put("resets_at_ms", resetMsStr.toString()),
                                ).put(
                                    JSONObject()
                                        .put("label", "Exhausted")
                                        .put("left_fraction", -0.1)
                                        .put("resets_at", "2026-12-22T18:00:00Z"),
                                ),
                        ),
                )
        val parsed = parseUsageModel(json)
        assertFalse(parsed.available)
        assertEquals("usage_window", parsed.usageWindowKind)
        assertEquals(3, parsed.usageWindows.size)
        assertEquals(35.0, parsed.usageWindows[0].usedPercent, 0.001)
        assertEquals(Instant.ofEpochMilli(resetMs).toString(), parsed.usageWindows[0].resetsAt)
        assertEquals(0.0, parsed.usageWindows[1].usedPercent, 0.001)
        assertEquals(Instant.ofEpochMilli(resetMsStr).toString(), parsed.usageWindows[1].resetsAt)
        assertEquals(100.0, parsed.usageWindows[2].usedPercent, 0.001)
        assertEquals("2026-12-22T18:00:00Z", parsed.usageWindows[2].resetsAt)

        // Top-level gauges + windows merge without duplicating matching labels.
        val merged =
            parseUsageModel(
                JSONObject()
                    .put("available", true)
                    .put(
                        "windows",
                        JSONArray().put(JSONObject().put("label", "5h Window").put("used_percent", 20.0)),
                    ).put(
                        "gauges",
                        JSONArray()
                            .put(JSONObject().put("label", "5h Window").put("left_fraction", 0.1))
                            .put(JSONObject().put("label", "Weekly").put("left_fraction", 0.4)),
                    ),
            )
        assertEquals(listOf("5h Window", "Weekly"), merged.usageWindows.map { it.label })
        assertEquals(20.0, merged.usageWindows[0].usedPercent, 0.001)
        assertEquals(60.0, merged.usageWindows[1].usedPercent, 0.001)
    }

    @Test
    fun parseBillingAndSubscriptionStateMergeTopLevelPlanUsageGaugesWithResetsAtMs() {
        val billingResetMs = 1_766_426_400_000L
        val subResetMs = 1_766_512_800_000L
        val billing =
            parseBillingState(
                JSONObject()
                    .put("ok", true)
                    .put("logged_in", true)
                    .put("org_name", "Org A")
                    .put("available", false)
                    .put(
                        "plan_usage",
                        JSONObject()
                            .put("kind", "usage_window")
                            .put(
                                "gauges",
                                JSONArray().put(
                                    JSONObject()
                                        .put("label", "5h Window")
                                        .put("left_fraction", 0.65)
                                        .put("resets_at_ms", billingResetMs),
                                ),
                            ),
                    ),
            )
        assertTrue(billing.ok)
        assertFalse(billing.usage.available)
        assertEquals("usage_window", billing.usage.usageWindowKind)
        assertEquals(
            35.0,
            billing.usage.usageWindows
                .single()
                .usedPercent,
            0.001,
        )
        assertEquals(
            Instant.ofEpochMilli(billingResetMs).toString(),
            billing.usage.usageWindows
                .single()
                .resetsAt,
        )

        val sub =
            parseSubscriptionState(
                JSONObject()
                    .put("ok", true)
                    .put("logged_in", true)
                    .put("org_id", "org-a")
                    .put("org_name", "Org A")
                    .put(
                        "usage",
                        JSONObject()
                            .put("available", false)
                            .put(
                                "windows",
                                JSONArray().put(
                                    JSONObject().put("label", "5h Window").put("used_percent", 40.0),
                                ),
                            ),
                    ).put(
                        "plan_usage",
                        JSONObject()
                            .put("kind", "usage_window")
                            .put(
                                "gauges",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("label", "5h Window")
                                            .put("left_fraction", 0.1)
                                            .put("resets_at_ms", subResetMs),
                                    ).put(
                                        JSONObject()
                                            .put("label", "7d Window")
                                            .put("left_fraction", 0.25)
                                            .put("resets_at_ms", subResetMs),
                                    ),
                            ),
                    ),
            )
        assertEquals(listOf("5h Window", "7d Window"), sub.usage.usageWindows.map { it.label })
        assertEquals(40.0, sub.usage.usageWindows[0].usedPercent, 0.001)
        assertEquals(75.0, sub.usage.usageWindows[1].usedPercent, 0.001)
        assertEquals(Instant.ofEpochMilli(subResetMs).toString(), sub.usage.usageWindows[1].resetsAt)

        val overview =
            AccountPlanOverview(
                usage = BillingUsageModel(available = false),
                billing = billing,
                subscription = sub,
            )
        val effective = resolveEffectiveBillingUsage(overview)
        assertEquals(listOf("5h Window", "7d Window"), effective.usageWindows.map { it.label })
        assertEquals(35.0, effective.usageWindows[0].usedPercent, 0.001)
        assertEquals(75.0, effective.usageWindows[1].usedPercent, 0.001)

        // Logged-out billing payload must not leak gauges into the merged usage view.
        val loggedOutOverview =
            AccountPlanOverview(
                usage = BillingUsageModel(available = false),
                billing = billing.copy(loggedIn = false),
                subscription = null,
            )
        assertTrue(resolveEffectiveBillingUsage(loggedOutOverview).usageWindows.isEmpty())
    }

    @Test
    fun recordOutcomeNeverDowngradesTrackedChargeWithChargeIdAndFailedPersistRollsBack() {
        val coord = BillingIdempotencyCoordinator(keyGenerator = { "k-1" })
        assertTrue(coord.recordWriteDispatchedPending("charge", "25.00", "k-1", subjectKey = "subj-a"))
        coord.recordChargeAccepted("charge", "25.00", "chg_a2", "k-1", subjectKey = "subj-a")

        // Late timeout / refusal / success outcomes must never downgrade or wipe an accepted chargeId.
        coord.recordOutcome(
            action = "charge",
            target = "25.00",
            succeeded = false,
            error = BillingEnvelopeError("network_error", "late timeout"),
            ambiguous = true,
            subjectKey = "subj-a",
        )
        assertEquals("chg_a2", coord.pendingChargeIdFor("charge", "25.00", subjectKey = "subj-a"))
        coord.recordOutcome(
            action = "charge",
            target = "25.00",
            succeeded = false,
            error = BillingEnvelopeError("idempotency_conflict", "conflict"),
            ambiguous = false,
            subjectKey = "subj-a",
        )
        assertEquals("chg_a2", coord.pendingChargeIdFor("charge", "25.00", subjectKey = "subj-a"))
        coord.recordOutcome("charge", "25.00", succeeded = true, error = null, subjectKey = "subj-a")
        assertEquals("chg_a2", coord.pendingChargeIdFor("charge", "25.00", subjectKey = "subj-a"))

        // Failing synchronous persist rolls back the in-memory IN_FLIGHT_UNCONFIRMED entry.
        val failPersistCoord =
            BillingIdempotencyCoordinator(
                keyGenerator = { "k-fail" },
                persist = { false },
            )
        assertFalse(failPersistCoord.recordWriteDispatchedPending("charge", "50.00", "k-fail", subjectKey = "subj-a"))
        assertFalse(failPersistCoord.hasPendingVerification)
        assertTrue(failPersistCoord.pendingUnconfirmedWritesFor("subj-a").isEmpty())
    }

    @Test
    fun lateCallbackForSettledOldKeyA1NeverOverwritesActiveSameAmountKeyA3() {
        val coord = BillingIdempotencyCoordinator(keyGenerator = { "key-a3" })
        // A1 settled and cleared, then A3 started for the exact same amount with key-a3.
        assertTrue(coord.recordWriteDispatchedPending("charge", "25.00", "key-a1", subjectKey = "subj-a"))
        assertTrue(coord.recordChargeAccepted("charge", "25.00", "chg_a1", echoedKey = "key-a1", subjectKey = "subj-a"))
        coord.recordChargeTerminal("chg_a1", subjectKey = "subj-a")
        assertTrue(coord.recordWriteDispatchedPending("charge", "25.00", "key-a3", subjectKey = "subj-a"))

        // Late callbacks carrying old key-a1 (with or without explicit expectedKey) must be rejected.
        assertFalse(
            coord.recordChargeAccepted(
                "charge",
                "25.00",
                "chg_a1_late",
                echoedKey = "key-a1",
                subjectKey = "subj-a",
                expectedKey = "key-a1",
            ),
        )
        assertFalse(
            coord.recordChargeAccepted(
                "charge",
                "25.00",
                "chg_a1_late",
                echoedKey = "key-a1",
                subjectKey = "subj-a",
            ),
        )
        coord.recordOutcome(
            action = "charge",
            target = "25.00",
            succeeded = true,
            error = null,
            subjectKey = "subj-a",
            expectedKey = "key-a1",
        )
        assertEquals("key-a3", coord.keyFor("charge", "25.00", subjectKey = "subj-a"))
        assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectKey = "subj-a"))
        assertEquals("key-a3", coord.pendingUnconfirmedWritesFor("subj-a").single().key)

        // Matching expectedKey-a3 succeeds normally.
        assertTrue(
            coord.recordChargeAccepted(
                "charge",
                "25.00",
                "chg_a3",
                echoedKey = "key-a3",
                subjectKey = "subj-a",
                expectedKey = "key-a3",
            ),
        )
        assertEquals("chg_a3", coord.pendingChargeIdFor("charge", "25.00", subjectKey = "subj-a"))
    }

    @Test
    fun adoptPendingOrgNameEntriesMigratesToOrgIdAndSettledChargeCannotBeRepended() {
        val legacySubjectKey = listOf("https://a.example", "user-1", "", "Org A", "", "bot-1").joinToString("\u001f")
        val orgIdSubjectKey = listOf("https://a.example", "user-1", "org-a", "", "", "bot-1").joinToString("\u001f")
        val coord = BillingIdempotencyCoordinator(keyGenerator = { "should-not-mint" })
        assertTrue(coord.recordWriteDispatchedPending("charge", "25.00", "key-legacy-1", subjectKey = legacySubjectKey))
        assertTrue(coord.recordChargeAccepted("charge", "25.00", "chg_legacy_1", "key-legacy-1", subjectKey = legacySubjectKey))

        assertTrue(
            coord.adoptPendingOrgNameEntries(
                serverLabel = "https://a.example",
                serverUserId = "user-1",
                botKey = "bot-1",
                orgName = "Org A",
                targetSubjectKey = orgIdSubjectKey,
            ),
        )
        assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectKey = legacySubjectKey))
        assertEquals("chg_legacy_1", coord.pendingChargeIdFor("charge", "25.00", subjectKey = orgIdSubjectKey))
        assertEquals("key-legacy-1", coord.keyFor("charge", "25.00", subjectKey = orgIdSubjectKey))

        // Once settled/cleared, late acceptance or re-dispatch with old chargeId/key cannot resurrect it.
        coord.recordChargeTerminal("chg_legacy_1", subjectKey = orgIdSubjectKey)
        assertTrue(coord.isChargeTerminal("chg_legacy_1", subjectKey = orgIdSubjectKey))
        assertTrue(coord.isKeySettled("key-legacy-1", subjectKey = orgIdSubjectKey))
        assertFalse(
            coord.recordChargeAccepted(
                "charge",
                "25.00",
                "chg_legacy_1",
                echoedKey = "key-legacy-1",
                subjectKey = orgIdSubjectKey,
                expectedKey = "key-legacy-1",
            ),
        )
        assertFalse(coord.recordWriteDispatchedPending("charge", "25.00", "key-legacy-1", subjectKey = orgIdSubjectKey))
        assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectKey = orgIdSubjectKey))
        assertFalse(coord.hasPendingVerification)
    }

    @Test
    fun adoptPendingOrgNameEntriesRefusesConflictWithExpectedOrgNameAndMismatchedTarget() {
        val legacyKeyA = listOf("https://a.example", "user-1", "", "Org A", "", "bot-1").joinToString("\u001f")
        val targetKeyB = listOf("https://a.example", "user-1", "org-b", "", "", "bot-1").joinToString("\u001f")
        val targetBlankOrgId = listOf("https://a.example", "user-1", "", "Org A", "", "bot-1").joinToString("\u001f")
        val targetOtherBot = listOf("https://a.example", "user-1", "org-a", "", "", "bot-2").joinToString("\u001f")
        val coord = BillingIdempotencyCoordinator(keyGenerator = { "unused" })
        assertTrue(coord.recordWriteDispatchedPending("charge", "25.00", "key-a", subjectKey = legacyKeyA))
        assertTrue(coord.recordChargeAccepted("charge", "25.00", "chg_a", "key-a", subjectKey = legacyKeyA))

        // Conflicting bill/org name A vs authoritative subscription org name B must NOT auto-migrate onto B.
        assertFalse(
            coord.adoptPendingOrgNameEntries(
                serverLabel = "https://a.example",
                serverUserId = "user-1",
                botKey = "bot-1",
                orgName = "Org A",
                targetSubjectKey = targetKeyB,
                expectedOrgName = "Org B",
            ),
        )
        assertFalse(
            coord.adoptPendingOrgNameEntries(
                serverLabel = "https://a.example",
                serverUserId = "user-1",
                botKey = "bot-1",
                orgName = "Org A",
                targetSubjectKey = targetBlankOrgId,
                expectedOrgName = "Org A",
            ),
        )
        assertFalse(
            coord.adoptPendingOrgNameEntries(
                serverLabel = "https://a.example",
                serverUserId = "user-1",
                botKey = "bot-1",
                orgName = "Org A",
                targetSubjectKey = targetOtherBot,
                expectedOrgName = "Org A",
            ),
        )
        assertEquals("chg_a", coord.pendingChargeIdFor("charge", "25.00", subjectKey = legacyKeyA))
        assertNull(coord.pendingChargeIdFor("charge", "25.00", subjectKey = targetKeyB))
    }
}
