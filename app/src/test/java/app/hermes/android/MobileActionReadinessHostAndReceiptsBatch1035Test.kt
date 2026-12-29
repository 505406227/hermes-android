package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class MobileActionReadinessHostAndReceiptsBatch1035Test {
    private val binding = MobileBinding("dev_1035", "m".repeat(43))
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://example.test",
            accountIdentity = "acct-1035",
            deviceId = binding.id,
            botProfile = "rose",
        )

    private class InMemoryPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = (data[key] as? String) ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = null

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = (data[key] as? Int) ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = (data[key] as? Long) ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = (data[key] as? Float) ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val updates = LinkedHashMap<String, Any?>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) updates[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = this

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) updates[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) updates[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) updates[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) updates[key] = value }

                override fun remove(key: String?) = apply { if (key != null) updates[key] = null }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    if (cleared) data.clear()
                    for ((k, v) in updates) {
                        if (v == null) data.remove(k) else data[k] = v
                    }
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private fun testContext(): Context {
        val stores = LinkedHashMap<String, SharedPreferences>()
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String?,
                mode: Int,
            ): SharedPreferences = stores.getOrPut(name.orEmpty()) { InMemoryPrefs() }
        }
    }

    private fun testAccount(
        ctx: Context,
        origin: String = "https://example.test/",
        client: OkHttpClient = OkHttpClient(),
    ): DashboardAccount {
        val url = origin.toHttpUrl()
        val api = signedInTestApi(url, client)
        return DashboardAccount(api, AccountStorageScope.beforeProviders(url, "acct-1035"), "acct-1035")
    }

    @Test
    fun temporaryFirstSendWaitsOnceCancellablyAndZeroWaitForOtherChats() =
        runBlocking {
            withTimeout(5_000L) {
                val ctx = testContext()
                val owner = testAccount(ctx)
                val draft = SessionState("editor").also { it.botProfile = "rose" }
                val existing =
                    SessionState("existing").also {
                        it.botProfile = "rose"
                        it.sessionId = "sid-1"
                    }
                val access = PhoneProfileAccess()
                val controller =
                    MobileActionChat(owner, { true }) { profile, fresh ->
                        val target = if (fresh) draft else existing
                        MobileChatPlan(owner, profile, access, if (fresh) "新私聊" else "当前私聊", { true }, fresh) {
                            MobileChatDestination(target) { true }
                        }
                    }

                // Persistent registration -> zero wait.
                val persistPlan = requireNotNull(controller.prepare(owner, "rose", true))
                assertTrue(
                    controller.start(
                        persistPlan,
                        MobileActionScope(),
                        windowPolicy = MobileWindowPolicy.persistent(allowBackground = false, allowScreenLocked = true),
                        persistentRegistration = true,
                    ),
                )
                assertNull(controller.temporaryNewChatRequest(draft))
                controller.stop(requireNotNull(controller.current))

                // Existing private chat -> zero wait.
                val existingPlan = requireNotNull(controller.prepare(owner, "rose", false))
                assertTrue(controller.start(existingPlan, MobileActionScope()))
                assertNull(controller.temporaryNewChatRequest(existing))
                controller.stop(requireNotNull(controller.current))

                // Explicit temporary new private chat -> waits once until markReceiverReady().
                val tempPlan = requireNotNull(controller.prepare(owner, "rose", true))
                assertTrue(controller.start(tempPlan, MobileActionScope()))
                val req = requireNotNull(controller.current)
                assertTrue(controller.temporaryNewChatRequest(draft) === req)
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { controller.awaitTemporaryFirstSendReady(req, draft) }
                assertFalse(waiter.isCompleted)
                req.markReceiverReady()
                assertEquals(TemporaryFirstSendWaitResult.READY, waiter.await())
                assertEquals(
                    TemporaryFirstSendWaitResult.READY,
                    controller.awaitTemporaryFirstSendReady(req, draft),
                )

                // Stop unblocks waiter with UNAVAILABLE.
                val controller2 =
                    MobileActionChat(owner, { true }) { profile, fresh ->
                        MobileChatPlan(owner, profile, access, "新私聊", { true }, fresh) {
                            MobileChatDestination(draft) { true }
                        }
                    }
                val tempPlan2 = requireNotNull(controller2.prepare(owner, "rose", true))
                assertTrue(controller2.start(tempPlan2, MobileActionScope()))
                val req2 = requireNotNull(controller2.current)
                val waiter2 = async(start = CoroutineStart.UNDISPATCHED) { controller2.awaitTemporaryFirstSendReady(req2, draft) }
                assertFalse(waiter2.isCompleted)
                controller2.stop(req2, explicitUserStop = true)
                assertEquals(TemporaryFirstSendWaitResult.UNAVAILABLE, waiter2.await())

                // Cancelled waiter propagates CancellationException cleanly.
                val controller3 =
                    MobileActionChat(owner, { true }) { profile, fresh ->
                        MobileChatPlan(owner, profile, access, "新私聊", { true }, fresh) {
                            MobileChatDestination(draft) { true }
                        }
                    }
                val tempPlan3 = requireNotNull(controller3.prepare(owner, "rose", true))
                assertTrue(controller3.start(tempPlan3, MobileActionScope()))
                val req3 = requireNotNull(controller3.current)
                val waiter3 = async(start = CoroutineStart.UNDISPATCHED) { controller3.awaitTemporaryFirstSendReady(req3, draft) }
                waiter3.cancel(CancellationException("user cancelled"))
                val threwCancel =
                    runCatching { waiter3.await() }.exceptionOrNull() is CancellationException
                assertTrue(threwCancel)
                controller3.stop(req3)
            }
        }

    @Test
    fun editBackToOriginalTextInvalidatesComposerCommandDraftAndOwnershipBlocksTurn() {
        val ctx = testContext()
        val owner = testAccount(ctx)
        val otherOwner = testAccount(ctx, "https://other.test/")
        val session =
            SessionState("editor").also {
                it.botProfile = "rose"
                it.input = "hello"
            }
        val captured = ComposerCommandDraft(session) { true }
        assertTrue(captured.current())
        session.input = "hello!"
        session.input = "hello"
        assertFalse(captured.current())

        val access = PhoneProfileAccess()
        var visible = true
        val controller =
            MobileActionChat(owner, { true }) { profile, fresh ->
                MobileChatPlan(owner, profile, access, "新私聊", { true }, fresh) {
                    MobileChatDestination(session) { visible }
                }
            }
        val plan = requireNotNull(controller.prepare(owner, "rose", true))
        assertTrue(controller.start(plan, MobileActionScope()))
        session.lastCreateKey = "sub-1"
        val req = requireNotNull(controller.current)
        req.markReceiverReady()
        val ownership = MobileTemporarySendOwnership(controller, req, session, "sub-1", plan, owner, "rose")
        assertTrue(ownership.verifyForTurn(session, "sub-1", owner))
        assertFalse(ownership.verifyForTurn(session, "sub-2", owner))
        assertFalse(ownership.verifyForTurn(session, "sub-1", otherOwner))
        visible = false
        assertFalse(ownership.verifyForTurn(session, "sub-1", owner))
        visible = true
        controller.stop(req, explicitUserStop = true)
        assertFalse(ownership.verifyForTurn(session, "sub-1", owner))
    }

    @Test
    fun optionalSessionToolCheckRequiresExactSessionAuthorityAndNeverBlocksOnUnknown() {
        assertFalse(canInspectSessionMobileTools(NativeChatContract.SessionAuthority, null, false, true))
        assertFalse(canInspectSessionMobileTools(NativeChatContract.SessionAuthority, "", false, true))
        assertFalse(canInspectSessionMobileTools(NativeChatContract.SessionAuthority, "s1", true, true))
        assertFalse(canInspectSessionMobileTools(NativeChatContract.PlainDesktop, "s1", false, true))
        assertFalse(canInspectSessionMobileTools(NativeChatContract.SessionAuthority, "s1", false, false))
        assertTrue(canInspectSessionMobileTools(NativeChatContract.SessionAuthority, "s1", false, true))

        val toolsObj = JSONObject().put("loaded", JSONArray().put("mobile_reminders_create")).put("lazy", false)
        val matching =
            JSONObject()
                .put("profile_name", "rose")
                .put("session_id", "s1")
                .put("tools", toolsObj)
        assertEquals(
            MobileSessionToolCheck.PRESENT,
            parseSessionMobileToolAvailability(matching, "rose", "s1", setOf("mobile_reminders_create")),
        )
        assertEquals(
            MobileSessionToolCheck.ABSENT,
            parseSessionMobileToolAvailability(matching, "rose", "s1", setOf("mobile_calendar_create")),
        )
        assertEquals(
            MobileSessionToolCheck.UNKNOWN,
            parseSessionMobileToolAvailability(matching, "other", "s1", setOf("mobile_reminders_create")),
        )
        assertEquals(
            MobileSessionToolCheck.UNKNOWN,
            parseSessionMobileToolAvailability(matching, "rose", "s2", setOf("mobile_reminders_create")),
        )
        val lazyEmpty =
            JSONObject()
                .put("profile_name", "rose")
                .put("session_id", "s1")
                .put("tools", JSONObject().put("loaded", JSONArray().put("other")).put("lazy", true))
        assertEquals(
            MobileSessionToolCheck.UNKNOWN,
            parseSessionMobileToolAvailability(lazyEmpty, "rose", "s1", setOf("mobile_reminders_create")),
        )
    }

    @Test
    fun mobileActionHostClosesOnlyMatchingOverlayAcrossAllThreeRootPaths() {
        val nav = MobileNavigation(HomePage.Chat)
        val settings = HermesWorkspace.Settings("rose")
        nav.workspace = settings
        nav.managementPage.value = "assist"
        val settingsHost = requireNotNull(MobileActionHost.capture(nav, "rose"))
        assertTrue(settingsHost is MobileActionHost.SettingsSheet)
        assertTrue(settingsHost.matches(nav))
        nav.managementPage.value = "other"
        assertFalse(settingsHost.matches(nav))
        nav.managementPage.value = "assist"
        nav.workspace = HermesWorkspace.Settings("rose")
        assertFalse(settingsHost.matches(nav))

        // Path 2: Settings -> MobileGrants
        nav.workspace = settings
        val grants1 = NavigationOverlay.Page(ParityRoute.MobileGrants, profile = "rose")
        nav.overlay = grants1
        val host2 = requireNotNull(MobileActionHost.capture(nav, "rose"))
        assertTrue(host2 is MobileActionHost.GrantsPage)
        assertTrue(host2.matches(nav))

        // Path 3: Chat drawer -> MobileGrants (workspace == null)
        nav.workspace = null
        val host3 = requireNotNull(MobileActionHost.capture(nav, "rose"))
        assertTrue(host3 is MobileActionHost.GrantsPage)
        assertTrue(host3.matches(nav))

        // Replacing MobileGrants with a newer page prevents closing the newer sheet.
        val grants2 = NavigationOverlay.Page(ParityRoute.MobileGrants, profile = "rose")
        nav.overlay = grants2
        assertFalse(host3.matches(nav))
        assertFalse(nav.closeMatchingOverlay(grants1))
        assertTrue(nav.overlay === grants2)
        assertTrue(nav.closeMatchingOverlay(grants2))
        assertNull(nav.overlay)

        // Unrelated overlay is rejected.
        nav.overlay = NavigationOverlay.Page(ParityRoute.ThemeGallery, profile = "rose")
        assertNull(MobileActionHost.capture(nav, "rose"))

        // MobileActionChat.start refuses before navigating away when revoked or locked.
        val ctx = testContext()
        val owner = testAccount(ctx)
        var opened = false
        val access = PhoneProfileAccess()
        val controller =
            MobileActionChat(owner, { true }) { profile, fresh ->
                MobileChatPlan(owner, profile, access, "新私聊", { true }, fresh) {
                    opened = true
                    MobileChatDestination(SessionState("editor").also { it.botProfile = profile }) { true }
                }
            }
        val plan = requireNotNull(controller.prepare(owner, "rose", true))
        assertFalse(controller.start(plan, MobileActionScope(), unlocked = { false }))
        assertFalse(opened)
        assertFalse(controller.start(plan, MobileActionScope(), revocationCheck = { false }))
        assertFalse(opened)
        assertFalse(
            controller.start(
                plan,
                MobileActionScope(),
                windowPolicy = MobileWindowPolicy(MobileGrantDuration.DENY),
            ),
        )
        assertFalse(opened)
    }

    @Test
    fun perItemReceiptDismissKeepsOtherReceiptsAndDedupWithoutTreatingAsSuccess() {
        val ctx = testContext()
        val scope = AccountStorageScope.beforeProviders("https://example.test/".toHttpUrl(), "acct-1035")
        val reg = MobileRegistration(ctx, scope, "rose", false)
        val receipts = MobileReceiptLog(ctx, scope, "rose")
        val task1 = MobileTask("req-1072-a", "l".repeat(32), "timers.start", JSONObject().put("duration_seconds", 30))
        val task2 = MobileTask("req-1072-b", "m".repeat(32), "timers.start", JSONObject().put("duration_seconds", 60))
        val task3 = MobileTask("req-1072-c", "n".repeat(32), "timers.start", JSONObject().put("duration_seconds", 90))

        reg.prepare(binding.id, withdrawing = false)
        reg.acknowledge(binding.id, withdrawn = false)
        reg.setPaused(true)
        val result2 = mobileResult("succeeded")
        receipts.prepare(binding, task1, mobileResult("succeeded"), parallel = true)
        receipts.prepare(binding, task2, result2, parallel = true)

        // Wrong deviceId is a strict no-op.
        assertFalse(reg.dismissUnverifiedReceipt("req-1072-a", expectedDeviceId = "wrong-dev"))
        assertEquals(listOf("req-1072-a", "req-1072-b"), reg.pendingReceiptIds())

        // Dismissing only task1 preserves task2, paired registration, and paused flag.
        assertTrue(reg.dismissUnverifiedReceipt("req-1072-a", expectedDeviceId = binding.id))
        assertEquals(listOf("req-1072-b"), reg.pendingReceiptIds())
        assertTrue(reg.registered)
        assertTrue(reg.paused)
        assertFalse(reg.withdrawn)

        // Dismissed task1 is NOT treated as success and stays deduped; task3 reserves normally.
        assertNull(receipts.previous(binding, task1))
        assertNull(receipts.reserve(binding, task1))
        val reserved3 = receipts.reserve(binding, task3)
        assertTrue(reserved3 != null)
        receipts.release(requireNotNull(reserved3))

        // Classifier matrix.
        val matchedRow =
            JSONObject()
                .put("id", task2.id)
                .put("profile", "rose")
                .put("device_id", binding.id)
                .put("operation", task2.operation)
                .put("status", "succeeded")
                .put("arguments", task2.arguments)
                .put("result", result2)
        val receipt2 = requireNotNull(receipts.outstanding(binding).singleOrNull { it.id == task2.id })
        assertEquals(
            MobileReceiptVerificationStatus.VERIFIED_SETTLED,
            classifyServerReceiptRecord(binding, "rose", receipt2, matchedRow),
        )
        val cancelledNull =
            JSONObject()
                .put("id", task2.id)
                .put("profile", "rose")
                .put("status", "cancelled")
                .put("result", JSONObject.NULL)
        assertEquals(
            MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE,
            classifyServerReceiptRecord(binding, "rose", receipt2, cancelledNull),
        )
        val wrongProfile = JSONObject(cancelledNull.toString()).put("profile", "other")
        assertEquals(
            MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED,
            classifyServerReceiptRecord(binding, "rose", receipt2, wrongProfile),
        )
        val wrongDeviceId = JSONObject(cancelledNull.toString()).put("device_id", "other-dev")
        assertEquals(
            MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED,
            classifyServerReceiptRecord(binding, "rose", receipt2, wrongDeviceId),
        )
        // #1104: running with null result stays pending/blocked, and missing "result" key is rejected.
        val runningNull =
            JSONObject()
                .put("id", task2.id)
                .put("profile", "rose")
                .put("device_id", binding.id)
                .put("status", "running")
                .put("result", JSONObject.NULL)
        assertEquals(
            MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED,
            classifyServerReceiptRecord(binding, "rose", receipt2, runningNull),
        )
        // Transition from running -> matching terminal succeeded verifies cleanly.
        assertEquals(
            MobileReceiptVerificationStatus.VERIFIED_SETTLED,
            classifyServerReceiptRecord(binding, "rose", receipt2, matchedRow),
        )
        val missingResultKey =
            JSONObject()
                .put("id", task2.id)
                .put("profile", "rose")
                .put("device_id", binding.id)
                .put("status", "cancelled")
        assertEquals(
            MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED,
            classifyServerReceiptRecord(binding, "rose", receipt2, missingResultKey),
        )

        // Temporary cleanup orphan deviceId clears when last pending receipt is dismissed.
        val regTemp = MobileRegistration(ctx, scope, "tempbot", false)
        val tempReceipts = MobileReceiptLog(ctx, scope, "tempbot")
        val tempTask = MobileTask("req-temp-1", "t".repeat(32), "timers.start", JSONObject().put("duration_seconds", 10))
        regTemp.prepare(binding.id, withdrawing = false)
        regTemp.temporary(binding.id)
        tempReceipts.prepare(binding, tempTask, mobileResult("succeeded"))
        regTemp.clearTemporary(binding.id)
        assertEquals(binding.id, regTemp.deviceId)
        assertTrue(regTemp.dismissUnverifiedReceipt(tempTask.id, expectedDeviceId = binding.id))
        assertNull(regTemp.deviceId)
        assertFalse(tempReceipts.hasPending)
    }

    @Test
    fun inspectReceiptReturnsUnverifiableOn404RetryableOn503AndRethrows401() =
        runBlocking {
            withTimeout(5_000L) {
                val codeRef = AtomicReference(404)
                withDashboardTestApi { server, api ->
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                MockResponse()
                                    .setResponseCode(codeRef.get())
                                    .setHeader("Content-Type", "application/json")
                                    .setBody("{}")
                        }
                    val ctx = testContext()
                    val account = DashboardAccount(api, AccountStorageScope.beforeProviders(api.origin, "acct-1035"), "acct-1035")
                    val client = account.api.mobileConnector("rose") {}
                    val receipts = MobileReceiptLog(ctx, account.storage, "rose")
                    val task = MobileTask("req-http-1", "h".repeat(32), "timers.start", JSONObject().put("duration_seconds", 15))
                    val receipt = receipts.prepare(binding, task, mobileResult("succeeded"))
                    assertEquals(
                        MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE,
                        client.inspectReceipt(binding, receipt),
                    )
                    codeRef.set(503)
                    assertEquals(
                        MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED,
                        client.inspectReceipt(binding, receipt),
                    )
                    codeRef.set(401)
                    val authErr = runCatching { client.inspectReceipt(binding, receipt) }.exceptionOrNull()
                    assertTrue(authErr is ApiException && authErr.httpCode == 401)
                }
            }
        }

    @Test
    fun phonePromptSnapshotFingerprintDetectsDisabledStatusOrCustomBlockChangesAndPreservesUnknownTurns() {
        val block = PromptBlock(title = "自定义规则", body = "请简短回复", phase = PromptPhase.Every, enabled = true)
        val initial =
            PhonePrompts(
                everyEnabled = true,
                deviceState = true,
                blocks = listOf(block),
            )
        val fp = initial.snapshotFingerprint(first = false)
        assertTrue(initial.matchesPromptSnapshot("context", fp, first = false))

        // Closing device status invalidates snapshot before submit / retry.
        val closedStatus = initial.copy(deviceState = false)
        assertNotEquals(fp, closedStatus.snapshotFingerprint(first = false))
        assertFalse(closedStatus.matchesPromptSnapshot("context", fp, first = false))

        // Closing custom block invalidates snapshot before submit / retry.
        val closedBlock = initial.copy(blocks = listOf(block.copy(enabled = false)))
        assertFalse(closedBlock.matchesPromptSnapshot("context", fp, first = false))

        // Missing fingerprint on non-blank prompt fails closed pre-submit.
        assertFalse(initial.matchesPromptSnapshot("context", null, first = false))

        // Round-trip persistence in NativeCheckpoint keeps fingerprint & first flag.
        val checkpoint =
            NativeCheckpoint(
                phonePrompt = "context",
                phonePromptFingerprint = fp,
                phonePromptFirst = true,
                locationUse = PhoneLocationPrecision.APPROXIMATE,
            )
        val decoded = NativeCheckpoint.decode(checkpoint.encode())
        assertEquals(fp, decoded.phonePromptFingerprint)
        assertTrue(decoded.phonePromptFirst)
        assertFalse(decoded.hasSubmissionRisk)

        // Unknown / maybeAccepted turns remain untouched (reconciliation never mutates content).
        val risky = checkpoint.copy(maybeAccepted = true)
        assertTrue(risky.hasSubmissionRisk)
        assertEquals("context", risky.phonePrompt)
        assertEquals(fp, risky.phonePromptFingerprint)

        // Empty prompt always matches regardless of toggles.
        assertTrue(closedStatus.matchesPromptSnapshot("", null, first = false))
    }

    @Test
    fun delayedAttachUsesSamplingTimeOrdinaryFingerprintAndRetryChecksSnapshot() {
        val block = PromptBlock(title = "规则", body = "简短", phase = PromptPhase.Every, enabled = true)
        val sampledSettings = PhonePrompts(everyEnabled = true, deviceState = true, blocks = listOf(block))
        val sampledOrdinaryFp = sampledSettings.snapshotFingerprint(first = false)
        val preview = PhonePromptPreview(listOf(PromptPreviewRow(PromptPhase.Every, "规则", "ctx")))
        val changedSettings = sampledSettings.copy(everyEnabled = false)
        val attached =
            NativeAttachment(
                contract = NativeChatContract.SessionAuthority,
                sessionId = "sid-1092",
                storedSessionId = "sid-1092",
                snapshot =
                    JSONObject()
                        .put("running", false)
                        .put("message_count", 1)
                        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "other"))),
            )
        val initial =
            NativeCheckpoint(
                phonePrompt = "first-ctx",
                phonePromptFingerprint = sampledSettings.snapshotFingerprint(first = true),
                phonePromptFirst = true,
            )
        val bound =
            initial.bindPhoneInput(
                account = "acct-1035",
                profile = "rose",
                attached = attached,
                submission = "sub-1092",
                created = true,
                previous = null,
                ordinary = preview,
                ordinaryPromptFingerprint = sampledOrdinaryFp,
            )
        assertNull(bound.pending)
        assertEquals(sampledOrdinaryFp, bound.checkpoint.phonePromptFingerprint)
        assertFalse(bound.checkpoint.phonePromptFirst)
        assertFalse(
            changedSettings.matchesPromptSnapshot(
                bound.checkpoint.phonePrompt,
                bound.checkpoint.phonePromptFingerprint,
                bound.checkpoint.phonePromptFirst,
            ),
        )

        // Explicit retry on maybeAccepted=true still validates snapshot against current settings.
        val risky = bound.checkpoint.copy(maybeAccepted = true)
        assertTrue(risky.hasSubmissionRisk)
        assertTrue(sampledSettings.matchesPromptSnapshot(risky.phonePrompt, risky.phonePromptFingerprint, risky.phonePromptFirst))
        assertFalse(changedSettings.matchesPromptSnapshot(risky.phonePrompt, risky.phonePromptFingerprint, risky.phonePromptFirst))
        val statusOff = sampledSettings.copy(deviceState = false)
        assertFalse(statusOff.matchesPromptSnapshot(risky.phonePrompt, risky.phonePromptFingerprint, risky.phonePromptFirst))
        val blockOff = sampledSettings.copy(blocks = listOf(block.copy(enabled = false)))
        assertFalse(blockOff.matchesPromptSnapshot(risky.phonePrompt, risky.phonePromptFingerprint, risky.phonePromptFirst))
        assertEquals("ctx", risky.phonePrompt)
        assertEquals(sampledOrdinaryFp, risky.phonePromptFingerprint)
    }

    @Test
    fun effectKeyForRequestIdSettlesOnlyMatchingReceiptWhilePreservingDedupAndUnrelatedEffect() {
        val ctx = testContext()
        val scope = AccountStorageScope.beforeProviders("https://example.test/".toHttpUrl(), "acct-1035")
        val reg = MobileRegistration(ctx, scope, "rose", false)
        val receipts = MobileReceiptLog(ctx, scope, "rose")
        val ledger = MobileEffectLedger(ctx, scope, "rose")
        val taskA = MobileTask("req-a-1090", "a".repeat(32), "timers.start", JSONObject().put("duration_seconds", 30))
        val taskB = MobileTask("req-b-1090", "b".repeat(32), "timers.start", JSONObject().put("duration_seconds", 60))
        val taskC = MobileTask("req-c-1090", "c".repeat(32), "timers.start", JSONObject().put("duration_seconds", 90))

        reg.prepare(binding.id, withdrawing = false)
        reg.temporary(binding.id)
        assertTrue(ledger.reserve(binding, taskA))
        receipts.prepare(binding, taskA, mobileResult("succeeded"), parallel = true)
        assertEquals(binding.effectKey(profile = "rose", task = taskA), binding.effectKeyForRequestId("rose", taskA.id))

        // Unrelated effect key C must NOT settle A.
        assertFalse(ledger.settle(binding.effectKeyForRequestId("rose", taskC.id)))
        assertEquals(binding.effectKeyForRequestId("rose", taskA.id), ledger.unconfirmed)

        // Dismissing A + settling matching effect key clears pending slot, keeps A deduped, unlocks B.
        assertTrue(reg.dismissUnverifiedReceipt(taskA.id, expectedDeviceId = binding.id))
        assertTrue(ledger.settle(binding.effectKeyForRequestId("rose", taskA.id)))
        assertNull(ledger.unconfirmed)
        assertFalse(ledger.canReserve(binding, taskA))
        assertNull(receipts.reserve(binding, taskA))
        assertTrue(ledger.canReserve(binding, taskB))
        val resB = receipts.reserve(binding, taskB)
        assertTrue(resB != null)
        receipts.release(requireNotNull(resB))
    }

    @Test
    fun persistentContactsGrantKeepsUncoveredCalendarActionTemporaryAndPreservesContactsOnStop() {
        val ctx = testContext()
        val owner = testAccount(ctx)
        val store = MobileGrantStore.forContext(ctx)
        val reg = MobileRegistration(ctx, owner.storage, "rose", false)
        reg.prepare(binding.id, withdrawing = false)
        reg.acknowledge(binding.id, withdrawn = false)

        val cal1Scope = MobileActionScope(WritableCalendar(1L, "工作", "fp-1"))
        val contactsGrant =
            MobileCapabilityGrant(
                grantId = "contacts-persistent-1097",
                subject = subject,
                capability = MobileCapability.CONTACTS,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(contactFields = setOf("name", "phone")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = true,
                allowScreenLocked = true,
                createdAtWallMs = System.currentTimeMillis(),
            )
        store.upsert(contactsGrant)
        assertFalse(hasPersistentGrant(store, subject, scope = cal1Scope))
        assertFalse(hasPersistentBackgroundGrant(store, subject, scope = cal1Scope))
        assertFalse(resolveActionWindowPolicy(store, subject, scope = cal1Scope).isIndefinite)
        // Bot-level persistent check remains true for unrelated contacts grant.
        assertTrue(hasPersistentGrant(store, subject))

        // READ-only calendar grant does not cover calendar CREATE action.
        val readOnlyCal =
            contactsGrant.copy(
                grantId = "cal-read-1097",
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(allCalendars = true),
            )
        store.upsert(readOnlyCal)
        assertFalse(hasPersistentGrant(store, subject, scope = cal1Scope))

        // CREATE restricted to calendar 2 does not cover calendar 1.
        val otherCalCreate =
            readOnlyCal.copy(
                grantId = "cal-2-create-1097",
                allowedOperations = setOf(MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("2")),
            )
        store.upsert(otherCalCreate)
        assertFalse(hasPersistentGrant(store, subject, scope = cal1Scope))
        assertFalse(resolveActionWindowPolicy(store, subject, scope = cal1Scope).isIndefinite)

        // Start temporary calendar chat -> waits once before first send; stop does not pause Contacts.
        val draft = SessionState("editor").also { it.botProfile = "rose" }
        val access = PhoneProfileAccess()
        val controller =
            MobileActionChat(owner, { true }) { profile, fresh ->
                MobileChatPlan(owner, profile, access, "新私聊", { true }, fresh) {
                    MobileChatDestination(draft) { true }
                }
            }
        val plan = requireNotNull(controller.prepare(owner, "rose", true))
        val policy = resolveActionWindowPolicy(store, subject, scope = cal1Scope)
        assertTrue(controller.start(plan, cal1Scope, windowPolicy = policy, persistentRegistration = false))
        val req = requireNotNull(controller.current)
        assertTrue(controller.temporaryNewChatRequest(draft) === req)
        controller.stop(req, explicitUserStop = true)
        assertTrue(reg.registered)
        assertFalse(reg.paused)
        assertTrue(hasPersistentGrant(store, subject))

        // Covered calendar 1 CREATE grant becomes persistent for cal1Scope.
        val cal1Create =
            otherCalCreate.copy(
                grantId = "cal-1-create-1097",
                dataScope = MobileDataScope(calendarIds = setOf("1")),
            )
        store.upsert(cal1Create)
        assertTrue(hasPersistentGrant(store, subject, scope = cal1Scope))
        assertTrue(hasPersistentBackgroundGrant(store, subject, scope = cal1Scope))
        assertTrue(resolveActionWindowPolicy(store, subject, scope = cal1Scope).isIndefinite)
    }
}
