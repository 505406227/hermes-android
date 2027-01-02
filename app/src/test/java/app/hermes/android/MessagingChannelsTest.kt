package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagingChannelsTest {
    private val httpClient = OkHttpClient()

    @Test
    fun platformsCrudCatalogInstallTestPostureAndRedactedPreviewGuard() =
        runTest {
            MockWebServer().use { server ->
                val client = MessagingChannelsClient(server.url("/"), httpClient)

                // 1. GET /api/messaging/platforms?profile=work
                server.enqueue(
                    MockResponse().setBody(
                        """
                        {
                          "signature": "sig-1234",
                          "gateway_start_command": "hermes gateway start",
                          "platforms": [
                            {
                              "id": "telegram",
                              "name": "Telegram",
                              "description": "Telegram bot adapter",
                              "docs_url": "https://hermes.docs/telegram",
                              "enabled": true,
                              "configured": true,
                              "gateway_running": true,
                              "state": "connected",
                              "error_code": null,
                              "error_message": null,
                              "updated_at": "2026-12-22T01:00:00Z",
                              "home_channel": {"chat_id": "1001"},
                              "disabled_by_relay": false,
                              "relay_fronted": false,
                              "relay_exclusive": false,
                              "ingress_url": null,
                              "env_vars": [
                                {
                                  "key": "TELEGRAM_BOT_TOKEN",
                                  "required": true,
                                  "is_set": true,
                                  "redacted_value": "1234***abcd",
                                  "value": null,
                                  "description": "Bot token",
                                  "prompt": "Bot Token",
                                  "help": "",
                                  "url": null,
                                  "is_password": true,
                                  "is_list": false,
                                  "advanced": false
                                },
                                {
                                  "key": "TELEGRAM_ALLOWED_USERS",
                                  "required": false,
                                  "is_set": true,
                                  "redacted_value": "1001,1002",
                                  "value": "1001,1002",
                                  "description": "Allowed users",
                                  "prompt": "Allowed Users",
                                  "help": "",
                                  "url": null,
                                  "is_password": false,
                                  "is_list": true,
                                  "advanced": false
                                }
                              ]
                            }
                          ],
                          "available": [
                            {
                              "name": "feishu",
                              "title": "Feishu",
                              "badge": "official",
                              "summary": "Feishu / Lark messaging integration",
                              "disclosure": "Installs official plugin",
                              "blocked": "",
                              "blocked_reason": "",
                              "install_command": "hermes plugins install feishu"
                            },
                            {
                              "name": "weixin",
                              "title": "WeChat (iLink)",
                              "badge": "verified",
                              "summary": "Personal WeChat via Tencent iLink Bot API",
                              "disclosure": "Requires QR scan login",
                              "blocked": "",
                              "blocked_reason": "",
                              "install_command": "hermes plugins install weixin"
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
                )
                val snap = client.getPlatforms(profile = "work")
                assertEquals("sig-1234", snap.signature)
                assertEquals(1, snap.platforms.size)
                assertEquals("telegram", snap.platforms[0].id)
                assertEquals("1001,1002", snap.platforms[0].envVars[1].value)
                assertEquals(2, snap.availableCatalog.size)
                assertEquals("feishu", snap.availableCatalog[0].name)
                assertEquals("weixin", snap.availableCatalog[1].name)
                assertEquals("/api/messaging/platforms?profile=work", server.takeRequest().path)

                // 2. Client-side guard blocks submitting redacted credential previews (0 HTTP calls!).
                val redactedErr =
                    runCatching {
                        client.updatePlatform("telegram", enabled = true, envUpdates = mapOf("TELEGRAM_BOT_TOKEN" to "1234***abcd"))
                    }.exceptionOrNull()
                assertTrue(redactedErr is ApiException)
                val sentinelErr =
                    runCatching {
                        client.updatePlatform(
                            "telegram",
                            enabled = true,
                            envUpdates = mapOf("TELEGRAM_BOT_TOKEN" to "«redacted:1234...abcd»"),
                        )
                    }.exceptionOrNull()
                assertTrue(sentinelErr is ApiException)
                assertEquals(1, server.requestCount)

                // 3. PUT /api/messaging/platforms/telegram
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"platform":"telegram","hot_served":true,"live":{"applied":true,"state":"connected"}}""",
                    ),
                )
                val updateRes =
                    client.updatePlatform(
                        platformId = "telegram",
                        enabled = true,
                        envUpdates = mapOf("TELEGRAM_ALLOWED_USERS" to "1001,1002,1003"),
                        clearEnvKeys = listOf("TELEGRAM_HOME_CHANNEL"),
                        profile = "work",
                    )
                assertTrue(updateRes.ok)
                assertTrue(updateRes.hotServed)
                assertEquals("connected", updateRes.liveState)
                val putReq = server.takeRequest()
                assertEquals("PUT", putReq.method)
                assertEquals("/api/messaging/platforms/telegram?profile=work", putReq.path)
                val putBody = JSONObject(putReq.body.readUtf8())
                assertEquals("work", putBody.getString("profile"))
                assertEquals("1001,1002,1003", putBody.getJSONObject("env").getString("TELEGRAM_ALLOWED_USERS"))

                // 4. POST /api/messaging/platforms/telegram/test with `deny_all` posture warning!
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"state":"connected","message":"Telegram is connected, but no users are authorized yet.","auth_posture":"deny_all"}""",
                    ),
                )
                val testRes = client.testPlatform("telegram", profile = "work")
                assertTrue(testRes.ok)
                assertEquals(PlatformAuthPosture.DENY_ALL, testRes.authPosture)
                assertTrue(testRes.needsAuthorizationWarning)
                assertEquals("/api/messaging/platforms/telegram/test?profile=work", server.takeRequest().path)

                // 5. POST /api/messaging/catalog/feishu/install
                server.enqueue(MockResponse().setBody("""{"ok":true,"platforms":["feishu"],"restart_required":false}"""))
                val installRes = client.installCatalogPlatform("feishu", profile = "work")
                assertTrue(installRes.ok)
                assertEquals(listOf("feishu"), installRes.installedPlatforms)
                assertEquals("/api/messaging/catalog/feishu/install?profile=work", server.takeRequest().path)

                // 6. Signature poll
                server.enqueue(MockResponse().setBody("""{"signature":"sig-5678"}"""))
                assertEquals("sig-5678", client.getPlatformsSignature(profile = "work"))
                assertEquals("/api/messaging/platforms/signature?profile=work", server.takeRequest().path)
            }
        }

    @Test
    fun telegramQuickSetupLifecyclePollingExpiryValidationAndCancel() =
        runTest {
            MockWebServer().use { server ->
                val client = MessagingChannelsClient(server.url("/"), httpClient)

                // Start
                server.enqueue(
                    MockResponse().setBody(
                        """
                        {
                          "pairing_id": "tg-pair-42",
                          "suggested_username": "hermes_demo_bot",
                          "deep_link": "https://t.me/HermesSetupBot?start=tg-pair-42",
                          "qr_payload": "https://t.me/HermesSetupBot?start=tg-pair-42",
                          "expires_at": "2026-12-22T12:10:00Z"
                        }
                        """.trimIndent(),
                    ),
                )
                val session = client.startTelegramOnboarding("Demo Hermes")
                assertEquals("tg-pair-42", session.pairingId)
                assertEquals("hermes_demo_bot", session.suggestedUsername)
                assertEquals("/api/messaging/telegram/onboarding/start", server.takeRequest().path)

                // Poll -> waiting
                server.enqueue(MockResponse().setBody("""{"status":"waiting","expires_at":"2026-12-22T12:10:00Z"}"""))
                assertTrue(client.pollTelegramOnboarding("tg-pair-42") is TelegramOnboardingPollState.Waiting)
                assertEquals("/api/messaging/telegram/onboarding/tg-pair-42", server.takeRequest().path)

                // Poll -> ready
                server.enqueue(
                    MockResponse().setBody(
                        """{"status":"ready","bot_username":"hermes_demo_bot","owner_user_id":"99887766","expires_at":"2026-12-22T12:10:00Z"}""",
                    ),
                )
                val ready = client.pollTelegramOnboarding("tg-pair-42") as TelegramOnboardingPollState.Ready
                assertEquals("hermes_demo_bot", ready.botUsername)
                assertEquals("99887766", ready.ownerUserId)
                server.takeRequest()

                // Non-numeric user ID rejected client-side (0 HTTP calls)
                val beforeCount = server.requestCount
                assertTrue(runCatching { client.applyTelegramOnboarding("tg-pair-42", listOf("@alice")) }.exceptionOrNull() is ApiException)
                assertEquals(beforeCount, server.requestCount)

                // Apply valid numeric IDs
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"platform":"telegram","bot_username":"hermes_demo_bot","needs_restart":false,"restart_started":true}""",
                    ),
                )
                val applied = client.applyTelegramOnboarding("tg-pair-42", listOf("99887766", "99887766", "12345"), profile = "default")
                assertTrue(applied.ok)
                assertFalse(applied.needsRestart)
                val applyReq = server.takeRequest()
                assertEquals("/api/messaging/telegram/onboarding/tg-pair-42/apply?profile=default", applyReq.path)
                val ids = JSONObject(applyReq.body.readUtf8()).getJSONArray("allowed_user_ids")
                assertEquals(2, ids.length())
                assertEquals("99887766", ids.getString(0))
                assertEquals("12345", ids.getString(1))

                // Expired 410 handling
                server.enqueue(MockResponse().setResponseCode(410).setBody("""{"detail":"Telegram setup expired."}"""))
                val expired = client.pollTelegramOnboarding("tg-old")
                assertTrue(expired is TelegramOnboardingPollState.Expired)
                server.takeRequest()

                // Cancel DELETE
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                assertTrue(client.cancelTelegramOnboarding("tg-pair-99"))
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/messaging/telegram/onboarding/tg-pair-99", delReq.path)
            }
        }

    @Test
    fun whatsAppQrOnboardingRelayAndPairingEndpointsWork() =
        runTest {
            MockWebServer().use { server ->
                val client = MessagingChannelsClient(server.url("/"), httpClient)

                // Reject invalid WhatsApp mode client-side
                assertTrue(runCatching { client.startWhatsAppOnboarding(mode = "invalid") }.exceptionOrNull() is ApiException)
                assertEquals(0, server.requestCount)

                // WhatsApp Start -> Poll -> Apply -> Cancel
                server.enqueue(
                    MockResponse().setBody(
                        """{"pairing_id":"wa-1","status":"waiting","qr_payload":"2@abc,def,ghi,jkl","expires_at":"2026-12-22T12:20:00Z","mode":"self-chat","allowed_users":"","account_id":null,"account_name":null,"account_phone":null,"error":null}""",
                    ),
                )
                val waStart = client.startWhatsAppOnboarding(mode = "self-chat", resetSession = true)
                assertEquals("waiting", waStart.status)
                assertEquals("2@abc,def,ghi,jkl", waStart.qrPayload)
                assertEquals("/api/messaging/whatsapp/onboarding/start", server.takeRequest().path)

                server.enqueue(
                    MockResponse().setBody(
                        """{"pairing_id":"wa-1","status":"connected","qr_payload":null,"expires_at":"2026-12-22T12:20:00Z","mode":"self-chat","allowed_users":"","account_id":"8613800138000@s.whatsapp.net","account_name":"Alice","account_phone":"8613800138000","error":null}""",
                    ),
                )
                val waConnected = client.pollWhatsAppOnboarding("wa-1")
                assertEquals("connected", waConnected.status)
                assertEquals("Alice", waConnected.accountName)
                assertEquals("/api/messaging/whatsapp/onboarding/wa-1", server.takeRequest().path)

                server.enqueue(MockResponse().setBody("""{"ok":true,"platform":"whatsapp","needs_restart":false,"restart_started":true}"""))
                val waApplied = client.applyWhatsAppOnboarding("wa-1", mode = "self-chat")
                assertTrue(waApplied.ok)
                assertEquals("/api/messaging/whatsapp/onboarding/wa-1/apply", server.takeRequest().path)

                server.enqueue(MockResponse().setResponseCode(410).setBody("""{"detail":"WhatsApp setup expired."}"""))
                assertEquals("expired", client.pollWhatsAppOnboarding("wa-old").status)
                server.takeRequest()

                // Relay linking
                server.enqueue(
                    MockResponse().setBody(
                        """{"platforms":{"telegram":{"dm_link":"https://t.me/TeamHermesBot","accounts":[{"platform_user_id":"777","display_name":"Bob"}]}}}""",
                    ),
                )
                val relay = client.getRelayLinks()
                assertEquals(1, relay.platforms.size)
                assertEquals("Bob", relay.platforms[0].accounts[0].displayName)
                assertEquals("/api/messaging/relay", server.takeRequest().path)

                server.enqueue(
                    MockResponse().setBody(
                        """{"code":"LINK99","command":"/link LINK99","dm_link":"https://t.me/TeamHermesBot"}""",
                    ),
                )
                val linkCode = client.requestRelayLink("telegram")
                assertEquals("LINK99", linkCode.code)
                assertEquals("/api/messaging/relay/telegram/link", server.takeRequest().path)

                server.enqueue(MockResponse().setBody("""{"status":"linked","platform_user_id":"888"}"""))
                assertEquals("linked", client.pollRelayLinkState("LINK99").status)
                assertEquals("/api/messaging/relay/link/LINK99", server.takeRequest().path)

                server.enqueue(MockResponse().setBody("""{"unlinked":true}"""))
                assertTrue(client.unlinkRelayAccount("telegram", "777"))
                val unlinkReq = server.takeRequest()
                assertEquals("DELETE", unlinkReq.method)
                assertEquals("/api/messaging/relay/telegram/accounts/777", unlinkReq.path)

                // Pairing approve / revoke / clear-pending
                server.enqueue(
                    MockResponse().setBody(
                        """{"pending":[{"platform":"telegram","request_id":"req-1","code":"ABCD12","user_id":"555","username":"charlie"}],"approved":[{"platform":"discord","user_id":"d-1","username":"dave"}]}""",
                    ),
                )
                val pairing = client.getPairing("work")
                assertEquals(1, pairing.pending.size)
                assertEquals(1, pairing.approved.size)
                assertEquals("/api/pairing?profile=work", server.takeRequest().path)

                server.enqueue(MockResponse().setBody("""{"ok":true,"user":{"user_id":"555","username":"charlie"}}"""))
                val approved = client.approvePairing("telegram", requestId = "req-1", profile = "work")
                assertTrue(approved.ok)
                assertEquals("555", approved.userId)
                assertEquals("/api/pairing/approve", server.takeRequest().path)

                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                assertTrue(client.revokePairing("discord", "d-1", profile = "work"))
                assertEquals("/api/pairing/revoke", server.takeRequest().path)

                server.enqueue(MockResponse().setBody("""{"ok":true,"cleared":3}"""))
                assertEquals(3, client.clearPendingPairing("work"))
                assertEquals("/api/pairing/clear-pending?profile=work", server.takeRequest().path)
            }
        }

    @Test
    fun qrCodeEncoderProducesValidIsoMatricesForTelegramAndWhatsAppPayloads() {
        val telegramLink = "https://t.me/HermesSetupBot?start=pair_9f2a8c1d"
        val tgQr = QrCodeEncoder.encode(telegramLink)
        assertEquals(tgQr.version * 4 + 17, tgQr.size)
        assertTrue(tgQr.version in 2..6)
        assertValidQrInvariants(tgQr)

        // Long WhatsApp multi-device pairing payload (>230 bytes -> Version 10+ with 16-bit length & version bits)
        val whatsAppPayload =
            "2@A1B2C3D4E5F6G7H8I9J0K1L2M3N4O5P6Q7R8S9T0U1V2W3X4Y5Z6,+/=" +
                "9876543210abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ," +
                "deviceKeyPayload12345678901234567890123456789012345678901234567890," +
                "sigData99887766554433221100aabbccddeeff,extraDeviceVerifyToken0123456789ABCDEF"
        assertTrue(whatsAppPayload.encodeToByteArray().size > 230)
        val waQr = QrCodeEncoder.encode(whatsAppPayload)
        assertTrue("Expected QR version >= 10 for ${whatsAppPayload.length}-byte payload, got ${waQr.version}", waQr.version >= 10)
        assertEquals(waQr.version * 4 + 17, waQr.size)
        assertValidQrInvariants(waQr)

        // Deterministic encoding
        assertEquals(tgQr, QrCodeEncoder.encode(telegramLink))
        // Empty payload rejected
        assertNotNull(runCatching { QrCodeEncoder.encode("") }.exceptionOrNull())
    }

    @Test
    fun pairingDisposeGuardAndExternalDeepLinkSchemeValidation() {
        // Applied pairing sessions MUST NOT trigger cancel DELETE on dispose; unapplied sessions MUST cancel.
        assertFalse(shouldCancelPairingOnDispose(pairingId = "tg-1", appliedOk = true))
        assertTrue(shouldCancelPairingOnDispose(pairingId = "tg-1", appliedOk = false))
        assertFalse(shouldCancelPairingOnDispose(pairingId = null, appliedOk = false))
        assertFalse(shouldCancelPairingOnDispose(pairingId = "", appliedOk = false))

        // HTTPS docs URLs allow valid https origins without userinfo, backslashes, or control characters.
        assertTrue(isSafeHttpsDocsUrl("https://hermes.docs/telegram"))
        assertTrue(isSafeHttpsDocsUrl("https://t.me/HermesSetupBot?start=pair_1"))
        assertFalse(isSafeHttpsDocsUrl("http://hermes.docs/telegram"))
        assertFalse(isSafeHttpsDocsUrl("tg://resolve?domain=HermesSetupBot&start=pair_1"))
        assertFalse(isSafeHttpsDocsUrl("https://user:pass@evil.example/x"))
        assertFalse(isSafeHttpsDocsUrl("https://@hermes.docs/telegram"))
        assertFalse(isSafeHttpsDocsUrl("https://hermes.docs/a b"))
        assertFalse(isSafeHttpsDocsUrl("https://hermes.docs\\evil.example"))
        assertFalse(isSafeHttpsDocsUrl("https://hermes.docs/a\nb"))
        assertFalse(isSafeHttpsDocsUrl("javascript:alert(1)"))

        // Telegram deep links allow only t.me / telegram.me / telegram.org HTTPS and tg://resolve.
        assertTrue(isSafeTelegramDeepLink("https://t.me/HermesSetupBot?start=pair_1"))
        assertTrue(isSafeTelegramDeepLink("https://telegram.me/HermesSetupBot?start=pair_1"))
        assertTrue(isSafeTelegramDeepLink("https://telegram.org/faq"))
        assertTrue(isSafeTelegramDeepLink("tg://resolve?domain=HermesSetupBot&start=pair_1"))
        assertTrue(isSafeTelegramDeepLink("tg://resolve/?domain=HermesSetupBot"))
        assertFalse(isSafeTelegramDeepLink("https://evil.example/t.me"))
        assertFalse(isSafeTelegramDeepLink("https://t.me.evil.example/bot"))
        assertFalse(isSafeTelegramDeepLink("https://user:pass@t.me/bot"))
        assertFalse(isSafeTelegramDeepLink("https://@t.me/bot"))
        assertFalse(isSafeTelegramDeepLink("https://t.me/bot name"))
        assertFalse(isSafeTelegramDeepLink("https://t.me\\@evil.example"))
        assertFalse(isSafeTelegramDeepLink("https://t.me/bot\r\nx"))
        assertFalse(isSafeTelegramDeepLink("tg://join?invite=abc"))
        assertFalse(isSafeTelegramDeepLink("tg://user@resolve?domain=HermesSetupBot"))
        assertFalse(isSafeTelegramDeepLink("tg://resolve/extra?domain=HermesSetupBot"))
        assertFalse(isSafeTelegramDeepLink("http://t.me/HermesSetupBot"))
        assertFalse(isSafeTelegramDeepLink("file:///etc/passwd"))
        assertFalse(isSafeTelegramDeepLink("intent://scan/#Intent;end"))
        assertFalse(isSafeTelegramDeepLink("javascript:alert(1)"))
        assertFalse(isSafeTelegramDeepLink("content://com.android.contacts/data"))
    }

    private fun assertValidQrInvariants(qr: QrCodeMatrix) {
        val s = qr.size
        // Top-left, top-right, bottom-left 7x7 finder outer borders & 3x3 centers
        for ((top, left) in listOf(0 to 0, 0 to (s - 7), (s - 7) to 0)) {
            for (i in 0..6) {
                assertTrue(qr.isDark(top, left + i))
                assertTrue(qr.isDark(top + 6, left + i))
                assertTrue(qr.isDark(top + i, left))
                assertTrue(qr.isDark(top + i, left + 6))
            }
            for (r in 2..4) {
                for (c in 2..4) {
                    assertTrue(qr.isDark(top + r, left + c))
                }
            }
        }
        // Timing patterns along row 6 and col 6 between finders
        for (i in 8 until s - 8) {
            assertEquals(i % 2 == 0, qr.isDark(6, i))
            assertEquals(i % 2 == 0, qr.isDark(i, 6))
        }
        // Mandatory dark module at (size - 8, 8)
        assertTrue(qr.isDark(s - 8, 8))
    }

    @Test
    fun onboardingPairingCleanupGuardDeduplicatesDeletesAndBlocksLatePollsAndStarts() =
        runTest {
            MockWebServer().use { server ->
                val client = MessagingChannelsClient(server.url("/"), httpClient)

                // 1. Manual cancel + dispose -> strictly 1 DELETE.
                val g1 = OnboardingPairingCleanupGuard()
                val start1 = g1.beginStart()
                assertTrue(g1.acceptStarted(start1, "tg-1"))
                assertTrue(g1.canAcceptPoll("tg-1"))
                assertTrue(g1.claimCancel("tg-1"))
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                client.cancelTelegramOnboarding("tg-1")
                assertFalse(g1.claimCancel("tg-1")) // onDispose after manual cancel must not fire 2nd DELETE
                assertFalse(g1.canAcceptPoll("tg-1")) // late poll cannot resurrect
                assertEquals(1, server.requestCount)
                assertEquals("DELETE", server.takeRequest().method)

                // 2. Unapplied dismiss -> 1 DELETE.
                val g2 = OnboardingPairingCleanupGuard()
                val start2 = g2.beginStart()
                assertTrue(g2.acceptStarted(start2, "wa-2"))
                assertTrue(g2.claimCancel("wa-2"))
                assertFalse(g2.claimCancel("wa-2"))
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                client.cancelWhatsAppOnboarding("wa-2")
                assertEquals(2, server.requestCount)
                assertEquals("DELETE", server.takeRequest().method)

                // 3. Dismiss after apply success -> 0 DELETE.
                val g3 = OnboardingPairingCleanupGuard()
                val start3 = g3.beginStart()
                assertTrue(g3.acceptStarted(start3, "tg-3"))
                g3.markApplied("tg-3")
                assertFalse(g3.claimCancel("tg-3"))
                assertFalse(g3.canAcceptPoll("tg-3"))
                assertEquals(2, server.requestCount)

                // 4. Late start after dispose -> rejected & orphan cancelled once.
                val g4 = OnboardingPairingCleanupGuard()
                val start4 = g4.beginStart()
                g4.dispose()
                assertFalse(g4.acceptStarted(start4, "tg-late"))
                assertTrue(g4.claimCancel("tg-late"))
                assertFalse(g4.claimCancel("tg-late"))

                // 5. M3: failed start token keeps existing pairing active; in-flight apply blocks concurrent DELETE.
                val g5 = OnboardingPairingCleanupGuard()
                val firstTok = g5.nextStartToken()
                assertTrue(g5.acceptStarted(firstTok, "tg-active"))
                val failedRetryTok = g5.nextStartToken()
                assertTrue(g5.canAcceptPoll("tg-active"))
                assertTrue(g5.beginApply("tg-active"))
                assertTrue(g5.isPendingUncertain("tg-active")) // inserted synchronously BEFORE network send
                assertFalse(g5.claimCancel("tg-active")) // cannot DELETE while apply is in flight
                g5.endApply("tg-active", ok = false, retainUncertain = false) // definite pre-send failure clears uncertain
                assertFalse(g5.isPendingUncertain("tg-active"))
                assertTrue(g5.claimCancel("tg-active"))
                assertFalse(g5.acceptStarted(failedRetryTok, "tg-active"))

                // 6. D8b-H3: CancellationException / uncertain apply keeps ID in pendingUncertainIds across dispose.
                val g6 = OnboardingPairingCleanupGuard()
                val tok6 = g6.nextStartToken()
                assertTrue(g6.acceptStarted(tok6, "tg-cancel-mid-apply"))
                assertTrue(g6.beginApply("tg-cancel-mid-apply"))
                assertTrue("tg-cancel-mid-apply" in g6.pendingUncertainIds())
                assertFalse(g6.beginApply("tg-cancel-mid-apply"))
                g6.endApply("tg-cancel-mid-apply", ok = false) // default retainUncertain=true (e.g. CancellationException)
                assertTrue(g6.isPendingUncertain("tg-cancel-mid-apply"))
                assertFalse(g6.claimCancel("tg-cancel-mid-apply"))
                assertFalse(g6.beginApply("tg-cancel-mid-apply"))
                val g6Restored = OnboardingPairingCleanupGuard()
                g6Restored.restorePendingUncertainIds(g6.pendingUncertainIds())
                assertTrue(g6Restored.isPendingUncertain("tg-cancel-mid-apply"))
                assertFalse(g6Restored.claimCancel("tg-cancel-mid-apply"))
            }
        }

    @Test
    fun executeJsonAwaitResponsePreservesDeleteBodyless501AndGuardSemantics() =
        runTest {
            MockWebServer().use { server ->
                val client = MessagingChannelsClient(server.url("/"), httpClient)

                // Bodyless DELETE sends empty body; blank 200 fails closed as uncertain (502, maybeAccepted=true), explicit ok=true succeeds.
                server.enqueue(MockResponse().setResponseCode(200).setBody(""))
                val blankDelErr = runCatching { client.cancelTelegramOnboarding("tg-empty") }.exceptionOrNull() as? ApiException
                assertEquals(502, blankDelErr?.httpCode)
                assertFalse(blankDelErr?.retryable ?: true)
                assertTrue(blankDelErr?.maybeAccepted == true)
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals(0L, delReq.bodySize)

                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
                assertTrue(client.cancelTelegramOnboarding("tg-ok"))
                val delOkReq = server.takeRequest()
                assertEquals("DELETE", delOkReq.method)
                assertEquals(0L, delOkReq.bodySize)

                // 501 is non-retryable and maybeAccepted=false.
                server.enqueue(MockResponse().setResponseCode(501).setBody("""{"detail":"unsupported"}"""))
                val err501 = runCatching { client.requestRelayLink("telegram") }.exceptionOrNull() as? ApiException
                assertEquals(501, err501?.httpCode)
                assertFalse(err501?.retryable ?: true)
                assertFalse(err501?.maybeAccepted ?: true)

                // 408 and 500 on write are non-retryable and maybeAccepted=true; 500 on GET stays retryable=true, maybeAccepted=false.
                server.enqueue(MockResponse().setResponseCode(408).setBody("""{"detail":"timeout"}"""))
                val err408 = runCatching { client.requestRelayLink("telegram") }.exceptionOrNull() as? ApiException
                assertEquals(408, err408?.httpCode)
                assertFalse(err408?.retryable ?: true)
                assertTrue(err408?.maybeAccepted == true)

                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"boom"}"""))
                val err500 = runCatching { client.requestRelayLink("telegram") }.exceptionOrNull() as? ApiException
                assertEquals(500, err500?.httpCode)
                assertFalse(err500?.retryable ?: true)
                assertTrue(err500?.maybeAccepted == true)

                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"boom"}"""))
                val getErr500 = runCatching { client.getPlatforms() }.exceptionOrNull() as? ApiException
                assertEquals(500, getErr500?.httpCode)
                assertTrue(getErr500?.retryable == true)
                assertFalse(getErr500?.maybeAccepted ?: true)

                // NativeWriteGuard abort unwraps original cause with zero HTTP requests.
                val beforeCount = server.requestCount
                val guarded =
                    MessagingChannelsClient(
                        server.url("/"),
                        httpClient,
                        beforeWrite = { throw ApiException("guard blocked", 403) },
                    )
                val guardErr = runCatching { guarded.requestRelayLink("telegram") }.exceptionOrNull() as? ApiException
                assertEquals(403, guardErr?.httpCode)
                assertEquals(beforeCount, server.requestCount)
            }
        }

    @Test
    fun strictGetValidationMalformedJsonBlankGetAndMutationReceiptsFailClosed() =
        runTest {
            MockWebServer().use { server ->
                val client = MessagingChannelsClient(server.url("/"), httpClient)

                // Invalid UTF-8 on GET -> 502 retryable=true, maybeAccepted=false; on write -> retryable=false, maybeAccepted=true.
                server.enqueue(
                    MockResponse().setBody(okio.Buffer().write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))),
                )
                val badUtf8Get = runCatching { client.getPlatforms() }.exceptionOrNull() as ApiException
                assertEquals(502, badUtf8Get.httpCode)
                assertTrue(badUtf8Get.retryable)
                assertFalse(badUtf8Get.maybeAccepted)

                server.enqueue(
                    MockResponse().setBody(okio.Buffer().write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))),
                )
                val badUtf8Write = runCatching { client.requestRelayLink("telegram") }.exceptionOrNull() as ApiException
                assertEquals(502, badUtf8Write.httpCode)
                assertFalse(badUtf8Write.retryable)
                assertTrue(badUtf8Write.maybeAccepted)

                // Duplicate JSON key / malformed JSON rejected cleanly as 502.
                server.enqueue(MockResponse().setBody("""{"platforms":[],"platforms":[]}"""))
                val dupKeyErr = runCatching { client.getPlatforms() }.exceptionOrNull() as ApiException
                assertEquals(502, dupKeyErr.httpCode)
                assertTrue(dupKeyErr.retryable)

                // Blank 2xx GET fails closed as 502 retryable=true.
                server.enqueue(MockResponse().setResponseCode(200).setBody("  "))
                val blankGet = runCatching { client.getPairing() }.exceptionOrNull() as ApiException
                assertEquals(502, blankGet.httpCode)
                assertTrue(blankGet.retryable)

                // Required top-level keys enforced on GET endpoints.
                server.enqueue(MockResponse().setBody("""{"signature":"s1"}"""))
                assertEquals(502, (runCatching { client.getPlatforms() }.exceptionOrNull() as ApiException).httpCode)
                server.enqueue(MockResponse().setBody("""{"pending":[]}"""))
                assertEquals(502, (runCatching { client.getPairing() }.exceptionOrNull() as ApiException).httpCode)
                server.enqueue(MockResponse().setBody("""{"approved":[]}"""))
                assertEquals(502, (runCatching { client.getPairing() }.exceptionOrNull() as ApiException).httpCode)
                server.enqueue(MockResponse().setBody("""{"status":"waiting"}"""))
                assertEquals(502, (runCatching { client.pollWhatsAppOnboarding("wa-1") }.exceptionOrNull() as ApiException).httpCode)
                server.enqueue(MockResponse().setBody("""{"pairing_id":"wa-1"}"""))
                assertEquals(502, (runCatching { client.pollWhatsAppOnboarding("wa-1") }.exceptionOrNull() as ApiException).httpCode)
                server.enqueue(MockResponse().setBody("""{}"""))
                assertEquals(502, (runCatching { client.pollRelayLinkState("CODE1") }.exceptionOrNull() as ApiException).httpCode)
                server.enqueue(MockResponse().setBody("""{}"""))
                assertEquals(502, (runCatching { client.getRelayLinks() }.exceptionOrNull() as ApiException).httpCode)

                // unlinkRelayAccount / revokePairing / clearPendingPairing fail closed on missing or non-boolean receipts.
                server.enqueue(MockResponse().setBody("""{"unlinked":false}"""))
                assertFalse(client.unlinkRelayAccount("telegram", "777"))
                server.enqueue(MockResponse().setBody("""{}"""))
                val unlinkMissing = runCatching { client.unlinkRelayAccount("telegram", "777") }.exceptionOrNull() as ApiException
                assertEquals(502, unlinkMissing.httpCode)
                assertTrue(unlinkMissing.maybeAccepted)

                server.enqueue(MockResponse().setBody("""{"ok":false}"""))
                assertFalse(client.revokePairing("telegram", "777"))
                server.enqueue(MockResponse().setBody("""{"ok":"true"}"""))
                val revokeBad = runCatching { client.revokePairing("telegram", "777") }.exceptionOrNull() as ApiException
                assertEquals(502, revokeBad.httpCode)
                assertTrue(revokeBad.maybeAccepted)

                server.enqueue(MockResponse().setBody("""{"cleared":3}"""))
                val clearNoOk = runCatching { client.clearPendingPairing() }.exceptionOrNull() as ApiException
                assertEquals(502, clearNoOk.httpCode)
                assertTrue(clearNoOk.maybeAccepted)
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                val clearNoCount = runCatching { client.clearPendingPairing() }.exceptionOrNull() as ApiException
                assertEquals(502, clearNoCount.httpCode)
                assertTrue(clearNoCount.maybeAccepted)
                server.enqueue(MockResponse().setBody("""{"ok":true,"cleared":1.5}"""))
                val clearFractional = runCatching { client.clearPendingPairing() }.exceptionOrNull() as ApiException
                assertEquals(502, clearFractional.httpCode)
                assertFalse(clearFractional.retryable)
                assertTrue(clearFractional.maybeAccepted)
                server.enqueue(MockResponse().setBody("""{"ok":true,"cleared":9999999999}"""))
                val clearOverflow = runCatching { client.clearPendingPairing() }.exceptionOrNull() as ApiException
                assertEquals(502, clearOverflow.httpCode)
                assertFalse(clearOverflow.retryable)
                assertTrue(clearOverflow.maybeAccepted)

                // startWhatsAppOnboarding (POST) marks missing pairing_id/status as maybeAccepted=true, retryable=false.
                server.enqueue(MockResponse().setBody("""{"status":"waiting"}"""))
                val waStartMissingId = runCatching { client.startWhatsAppOnboarding("bot") }.exceptionOrNull() as ApiException
                assertEquals(502, waStartMissingId.httpCode)
                assertFalse(waStartMissingId.retryable)
                assertTrue(waStartMissingId.maybeAccepted)
            }
        }

    @Test
    fun relayLinkPollHandles410And404InvalidJsonAuthErrorsAndClassifiesAllStatuses() =
        runTest {
            MockWebServer().use { server ->
                val client = MessagingChannelsClient(server.url("/"), httpClient)

                server.enqueue(MockResponse().setResponseCode(410).setBody("""{"detail":"expired"}"""))
                val expired = client.pollRelayLinkState("EXP1")
                assertEquals("EXP1", expired.code)
                assertEquals("expired", expired.status)
                assertEquals("/api/messaging/relay/link/EXP1", server.takeRequest().path)

                server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}"""))
                val notFound = client.pollRelayLinkState("MISS1")
                assertEquals("MISS1", notFound.code)
                assertEquals("not_found", notFound.status)
                assertEquals("/api/messaging/relay/link/MISS1", server.takeRequest().path)

                server.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
                val badJsonErr = runCatching { client.pollRelayLinkState("BAD1") }.exceptionOrNull() as ApiException
                assertEquals(502, badJsonErr.httpCode)
                assertFalse(badJsonErr is MessagingChannelsHttpException)
                assertTrue(badJsonErr.retryable)
                server.takeRequest()

                server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"unauthorized"}"""))
                val auth401 = runCatching { client.pollRelayLinkState("AUTH401") }.exceptionOrNull() as MessagingChannelsHttpException
                assertEquals(401, auth401.httpCode)
                server.takeRequest()

                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"forbidden"}"""))
                val auth403 = runCatching { client.pollRelayLinkState("AUTH403") }.exceptionOrNull() as MessagingChannelsHttpException
                assertEquals(403, auth403.httpCode)
                server.takeRequest()

                server.enqueue(
                    MockResponse()
                        .setResponseCode(429)
                        .setHeader("Retry-After", "12")
                        .setBody("""{"detail":"slow down"}"""),
                )
                val rate429 = runCatching { client.pollRelayLinkState("RATE429") }.exceptionOrNull() as MessagingChannelsHttpException
                assertEquals(429, rate429.httpCode)
                assertEquals("12", rate429.retryAfterHeader)
                server.takeRequest()

                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"unavailable"}"""))
                val err503 = runCatching { client.pollRelayLinkState("ERR503") }.exceptionOrNull() as MessagingChannelsHttpException
                assertEquals(503, err503.httpCode)
                server.takeRequest()

                server.enqueue(
                    MockResponse().setResponseCode(200).setBody(
                        """{"status":"linked","platform_user_id":"888","display_name":"Alice"}""",
                    ),
                )
                val linked = client.pollRelayLinkState("GOOD1")
                assertEquals("GOOD1", linked.code)
                assertEquals("linked", linked.status)
                assertEquals("888", linked.platformUserId)
                assertEquals("Alice", linked.displayName)
                server.takeRequest()

                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"code":"../evil","command":"/link ../evil"}"""))
                val unsafeCodeErr = runCatching { client.requestRelayLink("telegram") }.exceptionOrNull() as ApiException
                assertEquals(400, unsafeCodeErr.httpCode)
                server.takeRequest()
            }

            assertEquals(RelayLinkPollOutcome.LINKED, classifyRelayLinkStatus("linked"))
            assertEquals(RelayLinkPollOutcome.LINKED, classifyRelayLinkStatus(" LINKED "))
            assertEquals(RelayLinkPollOutcome.LINKED, classifyRelayLinkStatus("completed"))
            assertEquals(RelayLinkPollOutcome.LINKED, classifyRelayLinkStatus("Confirmed"))

            assertEquals(RelayLinkPollOutcome.PENDING, classifyRelayLinkStatus("pending"))
            assertEquals(RelayLinkPollOutcome.PENDING, classifyRelayLinkStatus(" waiting "))

            assertEquals(RelayLinkPollOutcome.EXPIRED, classifyRelayLinkStatus("expired"))
            assertEquals(RelayLinkPollOutcome.EXPIRED, classifyRelayLinkStatus("EXPIRED"))

            assertEquals(RelayLinkPollOutcome.NOT_FOUND, classifyRelayLinkStatus("not_found"))
            assertEquals(RelayLinkPollOutcome.NOT_FOUND, classifyRelayLinkStatus("NOT_FOUND"))

            assertEquals(RelayLinkPollOutcome.TERMINAL_ERROR, classifyRelayLinkStatus("cancelled"))
            assertEquals(RelayLinkPollOutcome.TERMINAL_ERROR, classifyRelayLinkStatus("revoked"))
            assertEquals(RelayLinkPollOutcome.TERMINAL_ERROR, classifyRelayLinkStatus("error"))
            assertEquals(RelayLinkPollOutcome.TERMINAL_ERROR, classifyRelayLinkStatus("failed"))
            assertEquals(RelayLinkPollOutcome.TERMINAL_ERROR, classifyRelayLinkStatus(""))
            assertEquals(RelayLinkPollOutcome.TERMINAL_ERROR, classifyRelayLinkStatus("   "))
            assertEquals(RelayLinkPollOutcome.TERMINAL_ERROR, classifyRelayLinkStatus("unknown_future_status"))
        }
}
