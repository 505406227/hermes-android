package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy

class MessagingChannelsScreenDiffTest {
    private val sampleFields =
        listOf(
            MessagingEnvField(
                key = "TELEGRAM_BOT_TOKEN",
                required = true,
                isSet = true,
                redactedValue = "1234***abcd",
                value = null,
                description = "Bot token",
                prompt = "Bot Token",
                help = "",
                docsUrl = null,
                isPassword = true,
                isList = false,
                advanced = false,
            ),
            MessagingEnvField(
                key = "TELEGRAM_ALLOWED_USERS",
                required = false,
                isSet = true,
                redactedValue = "1001,1002",
                value = "1001,1002",
                description = "Allowed users",
                prompt = "Allowed Users",
                help = "",
                docsUrl = null,
                isPassword = false,
                isList = true,
                advanced = false,
            ),
            MessagingEnvField(
                key = "TELEGRAM_ALLOWED_CHATS",
                required = false,
                isSet = true,
                redactedValue = "-1001,-1002",
                value = "-1001,-1002",
                description = "Allowed chats",
                prompt = "Allowed Chats",
                help = "",
                docsUrl = null,
                isPassword = false,
                isList = true,
                advanced = false,
            ),
        )

    private val initialValues =
        mapOf(
            "TELEGRAM_BOT_TOKEN" to "",
            "TELEGRAM_ALLOWED_USERS" to "1001,1002",
            "TELEGRAM_ALLOWED_CHATS" to "-1001,-1002",
        )

    @Test
    fun togglingEnabledWithUntouchedPrepopulatedListsSendsEmptyDiff() {
        val (updates, clears) =
            computeMessagingChannelEnvDiff(
                fields = sampleFields,
                initialValues = initialValues,
                draftValues = initialValues,
                dirtyKeys = emptySet(),
                clearedKeys = emptySet(),
            )
        assertTrue(updates.isEmpty())
        assertTrue(clears.isEmpty())
    }

    @Test
    fun editingSingleFieldSendsOnlyThatChangedKey() {
        val (updates, clears) =
            computeMessagingChannelEnvDiff(
                fields = sampleFields,
                initialValues = initialValues,
                draftValues = initialValues + ("TELEGRAM_ALLOWED_USERS" to "1001,1002,1003"),
                dirtyKeys = setOf("TELEGRAM_ALLOWED_USERS"),
                clearedKeys = emptySet(),
            )
        assertEquals(mapOf("TELEGRAM_ALLOWED_USERS" to "1001,1002,1003"), updates)
        assertTrue(clears.isEmpty())
    }

    @Test
    fun manuallyBlankingPrepopulatedAllowlistLeavesItUnchangedOnlyExplicitClearEntersClearList() {
        val (updatesBlank, clearsBlank) =
            computeMessagingChannelEnvDiff(
                fields = sampleFields,
                initialValues = initialValues,
                draftValues = initialValues + ("TELEGRAM_ALLOWED_USERS" to "   "),
                dirtyKeys = setOf("TELEGRAM_ALLOWED_USERS"),
                clearedKeys = emptySet(),
            )
        assertTrue(updatesBlank.isEmpty())
        assertTrue(clearsBlank.isEmpty())

        val (updatesEmpty, clearsEmpty) =
            computeMessagingChannelEnvDiff(
                fields = sampleFields,
                initialValues = initialValues,
                draftValues = initialValues + ("TELEGRAM_ALLOWED_USERS" to ""),
                dirtyKeys = setOf("TELEGRAM_ALLOWED_USERS"),
                clearedKeys = emptySet(),
            )
        assertTrue(updatesEmpty.isEmpty())
        assertTrue(clearsEmpty.isEmpty())

        val (updatesToggle, clearsToggle) =
            computeMessagingChannelEnvDiff(
                fields = sampleFields,
                initialValues = initialValues,
                draftValues = initialValues + ("TELEGRAM_ALLOWED_CHATS" to ""),
                dirtyKeys = emptySet(),
                clearedKeys = setOf("TELEGRAM_ALLOWED_CHATS"),
            )
        assertTrue(updatesToggle.isEmpty())
        assertEquals(listOf("TELEGRAM_ALLOWED_CHATS"), clearsToggle)
    }

    @Test
    fun editingBackToInitialOrLeavingSecretEmptyProducesNoUpdate() {
        val (updates, clears) =
            computeMessagingChannelEnvDiff(
                fields = sampleFields,
                initialValues = initialValues,
                draftValues = initialValues,
                dirtyKeys = setOf("TELEGRAM_BOT_TOKEN", "TELEGRAM_ALLOWED_USERS"),
                clearedKeys = emptySet(),
            )
        assertTrue(updates.isEmpty())
        assertTrue(clears.isEmpty())

        val (secretUpdates, secretClears) =
            computeMessagingChannelEnvDiff(
                fields = sampleFields,
                initialValues = initialValues,
                draftValues = initialValues + ("TELEGRAM_BOT_TOKEN" to "new-real-token"),
                dirtyKeys = setOf("TELEGRAM_BOT_TOKEN"),
                clearedKeys = emptySet(),
            )
        assertEquals(mapOf("TELEGRAM_BOT_TOKEN" to "new-real-token"), secretUpdates)
        assertTrue(secretClears.isEmpty())
    }

    @Test
    fun externalRefreshUpdatesUntouchedFieldsAndFlagsDirtyOrClearedAllowlistConflicts() {
        val refreshedFields =
            sampleFields.map { field ->
                when (field.key) {
                    "TELEGRAM_ALLOWED_USERS" -> field.copy(value = "B", redactedValue = "B")
                    "TELEGRAM_ALLOWED_CHATS" -> field.copy(value = "-2001", redactedValue = "-2001")
                    else -> field
                }
            }
        val merged =
            mergeRefreshedMessagingChannelValues(
                fields = refreshedFields,
                previousInitial = mapOf("TELEGRAM_BOT_TOKEN" to "", "TELEGRAM_ALLOWED_USERS" to "A", "TELEGRAM_ALLOWED_CHATS" to "-1001"),
                currentDraft = mapOf("TELEGRAM_BOT_TOKEN" to "", "TELEGRAM_ALLOWED_USERS" to "A,C", "TELEGRAM_ALLOWED_CHATS" to "-1001"),
                dirtyKeys = setOf("TELEGRAM_ALLOWED_USERS"),
                clearedKeys = emptySet(),
            )
        // Untouched field follows remote value cleanly; dirty field keeps A,C and surfaces conflict instead of silent overwrite.
        assertEquals("-2001", merged.nextInitialValues["TELEGRAM_ALLOWED_CHATS"])
        assertEquals("-2001", merged.nextDraftValues["TELEGRAM_ALLOWED_CHATS"])
        assertEquals("B", merged.nextInitialValues["TELEGRAM_ALLOWED_USERS"])
        assertEquals("A,C", merged.nextDraftValues["TELEGRAM_ALLOWED_USERS"])
        assertEquals(setOf("TELEGRAM_ALLOWED_USERS"), merged.conflictKeys)

        // Explicit clear on a field changed externally also flags a conflict and preserves pending clear state.
        val clearConflict =
            mergeRefreshedMessagingChannelValues(
                fields = refreshedFields,
                previousInitial = mapOf("TELEGRAM_BOT_TOKEN" to "", "TELEGRAM_ALLOWED_USERS" to "A", "TELEGRAM_ALLOWED_CHATS" to "-1001"),
                currentDraft = mapOf("TELEGRAM_BOT_TOKEN" to "", "TELEGRAM_ALLOWED_USERS" to "", "TELEGRAM_ALLOWED_CHATS" to "-2001"),
                dirtyKeys = emptySet(),
                clearedKeys = setOf("TELEGRAM_ALLOWED_USERS"),
            )
        assertEquals("B", clearConflict.nextInitialValues["TELEGRAM_ALLOWED_USERS"])
        assertEquals("", clearConflict.nextDraftValues["TELEGRAM_ALLOWED_USERS"])
        assertEquals(setOf("TELEGRAM_ALLOWED_USERS"), clearConflict.conflictKeys)

        // Dirty field that already equals refreshed remote value raises no conflict.
        val alreadyAligned =
            mergeRefreshedMessagingChannelValues(
                fields = refreshedFields,
                previousInitial = mapOf("TELEGRAM_BOT_TOKEN" to "", "TELEGRAM_ALLOWED_USERS" to "A", "TELEGRAM_ALLOWED_CHATS" to "-2001"),
                currentDraft = mapOf("TELEGRAM_BOT_TOKEN" to "", "TELEGRAM_ALLOWED_USERS" to "B", "TELEGRAM_ALLOWED_CHATS" to "-2001"),
                dirtyKeys = setOf("TELEGRAM_ALLOWED_USERS"),
                clearedKeys = emptySet(),
            )
        assertTrue(alreadyAligned.conflictKeys.isEmpty())
    }

    @Test
    fun enabledPatchIsOmittedUnlessSwitchWasToggled() {
        assertEquals(null, resolveMessagingChannelEnabledPatch(enabledDirty = false, enabled = true))
        assertEquals(null, resolveMessagingChannelEnabledPatch(enabledDirty = false, enabled = false))
        assertEquals(true, resolveMessagingChannelEnabledPatch(enabledDirty = true, enabled = true))
        assertEquals(false, resolveMessagingChannelEnabledPatch(enabledDirty = true, enabled = false))
    }

    @Test
    fun whatsAppPairingIds404StopPollRetryAfterApplyRetentionAndStrictUpdateReceipts() =
        runTest {
            assertFalse(hasMessagingChannelChanges(emptyMap(), emptyList(), null))
            assertTrue(hasMessagingChannelChanges(mapOf("K" to "V"), emptyList(), null))
            assertTrue(hasMessagingChannelChanges(emptyMap(), listOf("K"), null))
            assertTrue(hasMessagingChannelChanges(emptyMap(), emptyList(), false))

            assertEquals(7_000L, resolveOnboardingPollRetryDelayMs(ApiException("rate limit", 429, retryAfterHeader = "7")))
            assertEquals(3_000L, resolveOnboardingPollRetryDelayMs(ApiException("boom", 500)))
            // ServiceReadDeferred uses monotonic elapsed clock base (System.nanoTime() / 1_000_000L).
            assertEquals(
                15_000L,
                resolveOnboardingPollRetryDelayMs(
                    ServiceReadDeferred(ServiceIssue.RATE_LIMITED, retryAtMs = 1_015_000L),
                    defaultMs = 8_000L,
                    nowElapsedMs = 1_000_000L,
                ),
            )
            assertEquals(
                2_000L,
                resolveOnboardingPollRetryDelayMs(
                    ServiceReadDeferred(ServiceIssue.RATE_LIMITED, retryAtMs = 999_000L),
                    defaultMs = 8_000L,
                    nowElapsedMs = 1_000_000L,
                ),
            )
            assertEquals(
                8_000L,
                resolveOnboardingPollRetryDelayMs(
                    ServiceReadDeferred(ServiceIssue.CONNECTION, retryAtMs = null),
                    defaultMs = 8_000L,
                    nowElapsedMs = 1_000_000L,
                ),
            )
            assertTrue(shouldRetainPendingOnboardingApply(ApiException("lost", 503, maybeAccepted = true)))
            assertFalse(shouldRetainPendingOnboardingApply(ApiException("bad", 400, maybeAccepted = false)))
            // Direct AuthRefreshBackoffException (and wrapped cause) bypass pre-send lock on both executor and onboarding apply.
            val directBackoff = AuthRefreshBackoffException(httpCode = 429, retryAfterMs = 5_000L)
            val mappedDirect = mapMessagingChannelsFailure(directBackoff, write = true) as AuthRefreshBackoffApiException
            assertTrue(mappedDirect.backoff === directBackoff)
            assertEquals(5_000L, resolveOnboardingPollRetryDelayMs(mappedDirect))
            assertFalse(shouldRetainPendingOnboardingApply(mappedDirect))
            val wrappedBackoff = java.io.IOException("wrapper", directBackoff)
            val mappedWrapped = mapMessagingChannelsFailure(wrappedBackoff, write = true) as AuthRefreshBackoffApiException
            assertTrue(mappedWrapped.backoff === directBackoff)
            assertFalse(shouldRetainPendingOnboardingApply(mappedWrapped))
            val plainDisconnect = mapMessagingChannelsFailure(java.io.IOException("reset"), write = true) as ApiException
            assertTrue(plainDisconnect.maybeAccepted)
            assertTrue(shouldRetainPendingOnboardingApply(plainDisconnect))
            assertFalse(shouldCancelPairingOnDispose(pairingId = "-wa_1", appliedOk = false, pendingApply = true))
            assertTrue(shouldCancelPairingOnDispose(pairingId = "-wa_1", appliedOk = false, pendingApply = false))
            // Pending-apply set retains old unconfirmed ID across restart so disposing old ID never fires DELETE.
            val pendingAfterRestart = setOf("-wa_1")
            assertFalse(
                shouldCancelPairingOnDispose(
                    pairingId = "-wa_1",
                    appliedOk = false,
                    pendingApply = "-wa_1" in pendingAfterRestart,
                ),
            )
            assertTrue(
                shouldCancelPairingOnDispose(
                    pairingId = "-wa_2",
                    appliedOk = false,
                    pendingApply = "-wa_2" in pendingAfterRestart,
                ),
            )

            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).build()
            MockWebServer().use { server ->
                server.useHttps(serverKeys.sslSocketFactory(), false)
                server.start(loopback, 0)
                val origin =
                    server
                        .url("/")
                        .newBuilder()
                        .host("localhost")
                        .build()
                val client = MessagingChannelsClient(origin, http)
                try {
                    // WhatsApp pairing IDs allow leading '-' and '_' (upstream messaging.py:649).
                    server.enqueue(MockResponse().setResponseCode(200).setBody("""{"pairing_id":"-wa_1","status":"waiting"}"""))
                    assertEquals("waiting", client.pollWhatsAppOnboarding("-wa_1").status)
                    assertEquals("/api/messaging/whatsapp/onboarding/-wa_1", server.takeRequest().path)

                    // HTTP 404 stops WhatsApp polling with terminal status="not_found".
                    server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"missing"}"""))
                    val lost = client.pollWhatsAppOnboarding("_wa-2")
                    assertEquals("not_found", lost.status)
                    assertTrue(lost.isTerminal)
                    assertEquals("/api/messaging/whatsapp/onboarding/_wa-2", server.takeRequest().path)

                    // Channel names stay strict (leading '-' rejected with 0 outbound calls).
                    val reqBefore = server.requestCount
                    val badChan = runCatching { client.updatePlatform("-bad", enabled = true) }.exceptionOrNull() as ApiException
                    assertEquals(400, badChan.httpCode)
                    assertEquals(reqBefore, server.requestCount)

                    // 429 Retry-After: 120 returns full 120_000 ms (never clamped to 60s).
                    server.enqueue(
                        MockResponse()
                            .setResponseCode(429)
                            .setHeader("Retry-After", "120")
                            .setBody("""{"detail":"slow down"}"""),
                    )
                    val rateErr = runCatching { client.pollWhatsAppOnboarding("wa-3") }.exceptionOrNull() as ApiException
                    assertEquals(120_000L, resolveOnboardingPollRetryDelayMs(rateErr))
                    server.takeRequest()

                    // 503 HTTP-date Retry-After paired with server Date returns full 120_000 ms independent of local clock.
                    server.enqueue(
                        MockResponse()
                            .setResponseCode(503)
                            .setHeader("Date", "Tue, 29 Dec 2026 12:00:00 GMT")
                            .setHeader("Retry-After", "Tue, 29 Dec 2026 12:02:00 GMT")
                            .setBody("""{"detail":"maintenance"}"""),
                    )
                    val dateErr = runCatching { client.pollWhatsAppOnboarding("wa-4") }.exceptionOrNull() as MessagingChannelsHttpException
                    assertEquals("Tue, 29 Dec 2026 12:00:00 GMT", dateErr.dateHeader)
                    assertEquals(120_000L, resolveOnboardingPollRetryDelayMs(dateErr))
                    server.takeRequest()

                    // updatePlatform fails closed with maybeAccepted=true when ok!=true or platform missing.
                    val badBodies =
                        listOf(
                            """{"platform":"telegram"}""",
                            """{"ok":false,"platform":"telegram"}""",
                            """{"ok":true}""",
                            "",
                        )
                    for (badBody in badBodies) {
                        server.enqueue(MockResponse().setResponseCode(200).setBody(badBody))
                        val err =
                            runCatching {
                                client.updatePlatform("telegram", enabled = true)
                            }.exceptionOrNull() as ApiException
                        assertTrue("Expected maybeAccepted for body='$badBody'", err.maybeAccepted)
                        server.takeRequest()
                    }

                    // apply disconnect keeps maybeAccepted=true (pending reconciliation retained).
                    server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
                    val applyLost =
                        runCatching {
                            client.applyWhatsAppOnboarding("-wa_1", mode = "bot")
                        }.exceptionOrNull() as ApiException
                    assertTrue(applyLost.maybeAccepted)
                    assertTrue(shouldRetainPendingOnboardingApply(applyLost))
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun relayLinkPollStepFailureActionsAndSafeDmLinkHandleTerminalAuthAndBackoff() {
        val linkedByName =
            resolveRelayLinkPollStep(
                platform = "telegram",
                code = "CODE9",
                result = RelayLinkPollResult("CODE9", "completed", platformUserId = "u-42", displayName = "Alice"),
            )
        assertEquals(RelayLinkPollStepResult.Linked("已完成 telegram 中继绑定：Alice"), linkedByName)

        val linkedByUser =
            resolveRelayLinkPollStep(
                platform = "telegram",
                code = "CODE9",
                result = RelayLinkPollResult("CODE9", "confirmed", platformUserId = "u-42", displayName = " "),
            )
        assertEquals(RelayLinkPollStepResult.Linked("已完成 telegram 中继绑定：u-42"), linkedByUser)

        val linkedByCode =
            resolveRelayLinkPollStep(
                platform = "telegram",
                code = "CODE9",
                result = RelayLinkPollResult("CODE9", "linked", platformUserId = null, displayName = null),
            )
        assertEquals(RelayLinkPollStepResult.Linked("已完成 telegram 中继绑定"), linkedByCode)

        val pendingStep = resolveRelayLinkPollStep("telegram", "CODE9", RelayLinkPollResult("CODE9", "pending"))
        assertTrue(pendingStep is RelayLinkPollStepResult.ContinueWaiting)
        val waitingStep = resolveRelayLinkPollStep("telegram", "CODE9", RelayLinkPollResult("CODE9", "waiting"))
        assertTrue(waitingStep is RelayLinkPollStepResult.ContinueWaiting)
        assertEquals(
            RelayLinkPollStepResult.Terminated("绑定码已过期，请重新生成"),
            resolveRelayLinkPollStep("telegram", "CODE9", RelayLinkPollResult("CODE9", "expired")),
        )
        assertEquals(
            RelayLinkPollStepResult.Terminated("未找到该绑定码，可能已失效，请重新生成"),
            resolveRelayLinkPollStep("telegram", "CODE9", RelayLinkPollResult("CODE9", "not_found")),
        )
        assertEquals(
            RelayLinkPollStepResult.Terminated("绑定已终止（状态：bogus_state），请重新生成"),
            resolveRelayLinkPollStep("telegram", "CODE9", RelayLinkPollResult("CODE9", "bogus_state")),
        )
        val longPathStatus = "/home/alice/secret/" + "x".repeat(100)
        val sanitizedTerminal =
            resolveRelayLinkPollStep("telegram", "CODE9", RelayLinkPollResult("CODE9", longPathStatus))
                as RelayLinkPollStepResult.Terminated
        assertFalse(sanitizedTerminal.message.contains("/home/alice"))
        val extractedStatus =
            sanitizedTerminal.message
                .substringAfter("状态：")
                .substringBefore("）")
        assertTrue(extractedStatus.length <= 64)

        val stop401 =
            resolveRelayLinkPollFailure(
                MessagingChannelsHttpException("expired token", httpCode = 401, retryable = false, maybeAccepted = false),
            ) as RelayLinkPollFailureAction.Stop
        assertTrue(stop401.message.contains("登录已失效"))
        assertTrue(stop401.message.contains("expired token"))

        val stop403 =
            resolveRelayLinkPollFailure(
                MessagingChannelsHttpException("", httpCode = 403, retryable = false, maybeAccepted = false),
            ) as RelayLinkPollFailureAction.Stop
        assertTrue(stop403.message.contains("无权查询绑定状态"))
        assertFalse(stop403.message.contains("登录已失效"))

        assertEquals(
            RelayLinkPollFailureAction.Stop("未找到该绑定码，可能已失效，请重新生成"),
            resolveRelayLinkPollFailure(
                MessagingChannelsHttpException("missing", httpCode = 404, retryable = false, maybeAccepted = false),
            ),
        )
        assertEquals(
            RelayLinkPollFailureAction.Stop("绑定码已过期，请重新生成"),
            resolveRelayLinkPollFailure(
                MessagingChannelsHttpException("expired", httpCode = 410, retryable = false, maybeAccepted = false),
            ),
        )

        val stop400 =
            resolveRelayLinkPollFailure(
                ApiException("无效的绑定码：../bad", httpCode = 400, retryable = false),
            ) as RelayLinkPollFailureAction.Stop
        assertTrue(stop400.message.contains("绑定请求或绑定码无效"))

        val stop405 =
            resolveRelayLinkPollFailure(
                ApiException("method not allowed", httpCode = 405, retryable = false),
            ) as RelayLinkPollFailureAction.Stop
        assertTrue(stop405.message.contains("不支持"))

        val stop422 =
            resolveRelayLinkPollFailure(
                ApiException("unprocessable", httpCode = 422, retryable = false),
            ) as RelayLinkPollFailureAction.Stop
        assertTrue(stop422.message.contains("绑定请求或绑定码无效"))

        val stop501 =
            resolveRelayLinkPollFailure(
                ApiException("not implemented", httpCode = 501, retryable = false),
            ) as RelayLinkPollFailureAction.Stop
        assertTrue(stop501.message.contains("不支持"))

        val stopNonRetryable =
            resolveRelayLinkPollFailure(
                ApiException("fatal", httpCode = 418, retryable = false),
            ) as RelayLinkPollFailureAction.Stop
        assertTrue(stopNonRetryable.message.contains("无法继续查询绑定状态"))

        assertEquals(
            RelayLinkPollFailureAction.Stop("登录已失效，请重新登录后再绑定"),
            resolveRelayLinkPollFailure(ServiceReadDeferred(ServiceIssue.AUTHENTICATION, retryAtMs = null)),
        )
        assertEquals(
            RelayLinkPollFailureAction.Stop("无权查询绑定状态"),
            resolveRelayLinkPollFailure(ServiceReadDeferred(ServiceIssue.PERMISSION, retryAtMs = null)),
        )
        assertEquals(
            RelayLinkPollFailureAction.Stop("当前服务端不支持查询中继绑定状态"),
            resolveRelayLinkPollFailure(ServiceReadDeferred(ServiceIssue.UNSUPPORTED, retryAtMs = null)),
        )

        val retry429 =
            resolveRelayLinkPollFailure(
                MessagingChannelsHttpException(
                    message = "slow down",
                    httpCode = 429,
                    retryable = true,
                    maybeAccepted = false,
                    retryAfterHeader = "15",
                ),
            ) as RelayLinkPollFailureAction.Retry
        assertEquals(15_000L, retry429.delayMs)
        assertTrue(retry429.warning.contains("15 秒"))

        val retry503Default =
            resolveRelayLinkPollFailure(
                MessagingChannelsHttpException("busy", httpCode = 503, retryable = true, maybeAccepted = false),
            ) as RelayLinkPollFailureAction.Retry
        assertEquals(3_000L, retry503Default.delayMs)

        val retryDeferred =
            resolveRelayLinkPollFailure(
                failure = ServiceReadDeferred(ServiceIssue.RATE_LIMITED, retryAtMs = 1_010_000L),
                nowElapsedMs = 1_000_000L,
            ) as RelayLinkPollFailureAction.Retry
        assertEquals(10_000L, retryDeferred.delayMs)
        assertTrue(retryDeferred.warning.contains("请求过于频繁"))
        assertFalse(retryDeferred.warning.contains("RATE_LIMITED"))

        val retryAuthBackoff =
            resolveRelayLinkPollFailure(
                AuthRefreshBackoffApiException(AuthRefreshBackoffException(httpCode = 429, retryAfterMs = 6_000L)),
            ) as RelayLinkPollFailureAction.Retry
        assertEquals(6_000L, retryAuthBackoff.delayMs)

        assertEquals("https://t.me/TeamHermesBot", resolveSafeRelayDmLink("https://t.me/TeamHermesBot", "https://t.me/OtherBot"))
        assertEquals("https://t.me/OtherBot", resolveSafeRelayDmLink("   ", "https://t.me/OtherBot"))
        assertEquals(null, resolveSafeRelayDmLink("javascript:alert(1)", "https://t.me/OtherBot"))
        assertEquals(null, resolveSafeRelayDmLink(null, "http://insecure.example/bot"))
        assertEquals(null, resolveSafeRelayDmLink("", null))
    }
}
