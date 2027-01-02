package app.hermes.android

import app.hermes.android.gateway.InMemoryLocalCalendarIdempotencyLedger
import app.hermes.android.gateway.LocalCalendarBridgeProtocol
import app.hermes.android.gateway.LocalCalendarOwnership
import app.hermes.android.gateway.LocalCalendarResponse
import app.hermes.android.gateway.PhoneCalendarTaskHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PhoneBridgeTest {
    private class Client(
        parent: CoroutineScope,
        val profiles: Boolean = true,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        onComputerTurnEnded: ((String?, PhoneCallScope?, Long) -> Unit)? = null,
        computerEnabled: Boolean = false,
        computerOverride: ((PhoneCallScope, String, () -> Boolean) -> PhoneComputerParseResult)? = null,
        clockOverride: (() -> Long)? = null,
        onDiagnostic: ((PhoneBridgeDiagnosticEvent) -> Unit)? = null,
        authorizeLeaseOverride: (
            suspend (PhoneCallScope, String, PhoneFileRequest, Long, () -> Unit) -> PhoneFileExecutionLease?
        )? = null,
    ) {
        var enabled = true
        var allow = true
        var now = 0L
        var run = NativeAdmission("A", 1)
        var wait: CompletableDeferred<Unit>? = null
        var decision: CompletableDeferred<Boolean>? = null
        val asked = CompletableDeferred<Unit>()
        val began = CompletableDeferred<Unit>()
        var canContinue: (() -> Boolean)? = null
        var onCurrent: () -> Unit = {}
        val outputs = Channel<JSONObject>(32)
        val actions = AtomicInteger()
        val receipts = AtomicInteger()
        val closed = CompletableDeferred<Unit>()

        @Volatile var unlocked = true
        var locked: (() -> Unit)? = null
        val roster = PhoneProfileGrants().apply { retain(listOf("rose", "lily")) }
        val originalAccess = roster.capture("rose")
        val link =
            PhoneBridge(
                "id-phone",
                "rose",
                PhoneProtocol(true, profiles, profiles, allowlist = profiles),
                parent,
                profileAccess = originalAccess,
                phoneLock =
                    object : PhoneLock {
                        override fun unlocked() = unlocked

                        override fun observe(onLock: () -> Unit): AutoCloseable {
                            locked = onLock
                            return AutoCloseable { locked = null }
                        }
                    },
                current = {
                    onCurrent()
                    enabled
                },
                scope = { if (it == "c") PhoneCallScope(it, "epoch", run) else null },
                canWrite = false,
                approve = { _, _ ->
                    asked.complete(Unit)
                    decision?.await() ?: allow
                },
                onPhone = { _, _, _ -> { completed -> if (completed) receipts.incrementAndGet() } },
                clock = clockOverride ?: { now },
                create = { _, _, valid -> makeExecution(valid) },
                send = { outputs.trySend(it) },
                computer =
                    computerOverride ?: if (computerEnabled) {
                        { _, _, valid -> PhoneComputerParseResult.Ready(makeExecution(valid)) }
                    } else {
                        null
                    },
                dispatcher = dispatcher,
                authorizeLease = authorizeLeaseOverride,
                onComputerTurnEnded = onComputerTurnEnded,
                onDiagnostic = onDiagnostic,
            )

        private fun makeExecution(valid: () -> Boolean): PhoneExecution {
            canContinue = valid
            return object : PhoneExecution {
                override suspend fun execute(
                    command: String,
                    cwd: String?,
                    input: String?,
                    seconds: Int,
                ): JSONObject {
                    check(valid())
                    actions.incrementAndGet()
                    began.complete(Unit)
                    if (command == "blocked") {
                        withContext(NonCancellable) { wait?.await() }
                    } else {
                        wait?.await()
                    }
                    return deviceOutput("ok", 0, false)
                }

                override suspend fun dispose() {
                    closed.complete(Unit)
                }
            }
        }

        private var serial = 0

        fun request(
            name: String,
            params: JSONObject = JSONObject(),
            id: String = "srq-${++serial}",
        ) {
            val base = JSONObject().put("device_id", "id-phone").put("session_id", "c")
            if (profiles) base.put("profile", "rose")
            params.keys().forEach { base.put(it, params.get(it)) }
            link.receive(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", "device.$name")
                    .put("params", base),
            )
        }

        fun auth(call: String = "a") = JSONObject().put("tool", "read_file").put("tool_call_id", call).put("summary", "read")

        suspend fun grant(): String {
            request("authorize", auth())
            return result().getString("grant")
        }

        fun command(
            grant: String,
            id: String = "step",
        ) = JSONObject().put("exec_id", id).put("command", "pwd").put("grant", grant)

        suspend fun response() = withTimeout(4000) { outputs.receive() }

        suspend fun result() = response().getJSONObject("result")

        suspend fun error() = response().getJSONObject("error").getInt("code")
    }

    private fun verify(
        profiles: Boolean = true,
        run: suspend Client.() -> Unit,
    ) = runBlocking {
        val client = Client(this, profiles)
        try {
            client.run()
        } finally {
            client.link.close()
        }
    }

    @Test
    fun approvalCoversSetupAndTheCallButNeverAReplayOrOtherBot() =
        verify {
            val token = grant()
            assertEquals(0, receipts.get())
            request("exec", command(token).put("profile", "lily"))
            assertEquals(4403, error())
            request("exec", command(token).put("session_id", "d"))
            assertEquals(4403, error())
            request("exec", command(token).put("device_id", "other"))
            assertEquals(4404, error())
            request("exec", command(token), "srq-test")
            assertEquals(0, result().getInt("exit_code"))
            request("exec", command(token, "extra"), "srq-test")
            assertEquals(4403, error())
            request("exec", command(token))
            assertEquals(4403, error())
            request("exec", command(token, "read"))
            assertEquals("ok", result().getString("output"))
            request("release", JSONObject().put("grant", token))
            assertTrue(result().getBoolean("released"))
            request("exec", command(token, "after"))
            assertEquals(4403, error())
            withTimeout(2000) { closed.await() }
            assertEquals(2, actions.get())
        }

    @Test
    fun expiredGrantDisconnectChangedAccountAndTurnAreDenied() =
        verify {
            val token = grant()
            enabled = false
            request("exec", command(token))
            assertEquals(4403, error())
            enabled = true
            run = NativeAdmission("B", 2)
            request("exec", command(token))
            assertEquals(4403, error())
            val token2 = grant()
            now = 180001L
            request("exec", command(token2))
            assertEquals(4403, error())
            link.detach("c")
            request("exec", command(token2))
            assertEquals(4403, error())
            assertEquals(0, actions.get())
        }

    @Test
    fun refusedAndReadOnlyOperationsDoNotCreateGrants() =
        verify {
            request("authorize", auth().put("tool", "write_file"))
            assertTrue(result().getBoolean("denied"))
            request("authorize", auth().put("tool", "computer_use"))
            assertTrue(result().getBoolean("denied"))
            allow = false
            request("authorize", auth())
            assertTrue(result().getBoolean("denied"))
            request("exec", command("unissued"))
            assertEquals(4403, error())
            assertEquals(0, receipts.get())
        }

    @Test
    fun preV111UnscopedRequestsWithoutAllowlistAreAlwaysDenied() =
        verify(false) {
            request("authorize", auth())
            assertEquals(4403, error())
            request("authorize", auth("second"))
            assertEquals(4403, error())
        }

    @Test
    fun cancellationKillsTheWholeCall() =
        verify {
            val token = grant()
            wait = CompletableDeferred()
            request("exec", command(token))
            withTimeout(2000) { began.await() }
            request("cancel", JSONObject().put("exec_id", "step"))
            val responses = listOf(response(), response())
            assertTrue(responses.any { it.optJSONObject("result")?.optBoolean("cancelled") == true })
            assertTrue(responses.any { it.optJSONObject("error")?.optInt("code") == 4403 })
            withTimeout(2000) { closed.await() }
            request("exec", command(token, "after"))
            assertEquals(4403, error())
            assertEquals(1, actions.get())
        }

    @Test fun screenOffDismissesThePendingQuestionBeforeAnAnswerAndDoesNotReplayIt() =
        verify {
            decision = CompletableDeferred()
            request("authorize", auth())
            withTimeout(2000) { asked.await() }
            checkNotNull(locked).invoke()
            assertEquals(4403, error())
            decision?.complete(true)
            request("authorize", auth())
            assertTrue(result().getBoolean("denied"))
            assertNull(canContinue)
            request("authorize", auth("new"))
            assertTrue(result().has("grant"))
        }

    @Test fun authorizationReportsOnlyTheTimeLeftAfterWaitingForConsent() =
        verify {
            decision = CompletableDeferred()
            request("authorize", auth())
            withTimeout(2000) { asked.await() }
            now = 50_500L
            decision?.complete(true)
            val granted = result()
            assertEquals("once", granted.getString("scope"))
            assertEquals(129, granted.getInt("expires_in_s"))
            now = 180_000L
            request("exec", command(granted.getString("grant")))
            assertEquals(4403, error())
            assertEquals(0, actions.get())
        }

    @Test fun screenOffDisposesAnIdleFolderGrantWithoutRemovingTheFolderOrClosingTheSocket() =
        verify {
            val token = grant()
            checkNotNull(locked).invoke()
            withTimeout(2000) { closed.await() }
            assertFalse(checkNotNull(canContinue).invoke())
            request("exec", command(token))
            assertEquals(4403, error())
            assertEquals(0, actions.get())
            request("authorize", auth("new"))
            val fresh = result().getString("grant")
            request("exec", command(fresh))
            assertEquals("ok", result().getString("output"))
        }

    @Test fun aLockObservedBeforeTheBroadcastKillsPriorGrantsAndRejectsNewRequests() =
        verify {
            val token = grant()
            unlocked = false
            request("authorize", auth("different"))
            assertEquals(4403, error())
            unlocked = true
            request("exec", command(token))
            assertEquals(4403, error())
            assertEquals(0, actions.get())
        }

    @Test fun aBlockedProviderCannotContinueOrReturnBytesAfterAQuickUnlock() =
        verify {
            val token = grant()
            wait = CompletableDeferred()
            request("exec", command(token).put("command", "blocked"))
            withTimeout(2000) { began.await() }
            checkNotNull(locked).invoke()
            assertFalse(checkNotNull(canContinue).invoke())
            wait?.complete(Unit)
            assertEquals(4403, error())
            assertEquals(0, receipts.get())
            request("exec", command(token, "write"))
            assertEquals(4403, error())
            assertEquals(1, actions.get())
        }

    @Test fun aFolderOnlyGrantDiesImmediatelyAndCannotUseARestoredBotPeriod() =
        verify {
            val other = roster.capture("lily")
            val token = grant()
            roster.restrict(listOf("lily"))
            roster.retain(listOf("rose", "lily"))
            assertTrue(other.current)
            assertSame(other, roster.capture("lily"))
            assertTrue(roster.capture("rose").current)
            assertFalse(originalAccess.current)
            assertFalse(checkNotNull(canContinue).invoke())
            withTimeout(2000) { closed.await() }
            request("exec", command(token))
            assertEquals(4403, error())
            request("authorize", auth("new"))
            assertEquals(4403, error())
            assertEquals(0, actions.get())
        }

    @Test fun aPendingFolderApprovalCannotBeAnsweredUnderANewRoster() =
        verify {
            decision = CompletableDeferred()
            request("authorize", auth())
            withTimeout(2000) { asked.await() }
            roster.restrict(listOf("lily"))
            roster.retain(listOf("rose", "lily"))
            decision?.complete(true)
            assertEquals(4403, error())
            assertNull(canContinue)
            assertEquals(0, actions.get())
        }

    @Test fun aFolderReadInProgressCannotReturnDataAfterRosterRemovalAndRapidReadmission() =
        verify {
            val token = grant()
            wait = CompletableDeferred()
            request("exec", command(token).put("command", "blocked"))
            withTimeout(2000) { began.await() }
            roster.restrict(listOf("lily"))
            roster.retain(listOf("rose", "lily"))
            wait?.complete(Unit)
            assertFalse(checkNotNull(canContinue).invoke())
            assertEquals(4403, error())
            assertEquals(0, receipts.get())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun withdrawalsBeforeTheIoWorkerRunsRetireAllQueuedStepsAndTheGrant() =
        runTest {
            for (stop in listOf("cancel", "release", "withdraw", "lock", "detach", "roster")) {
                val client = Client(this, dispatcher = StandardTestDispatcher(testScheduler))
                try {
                    with(client) {
                        val token = grant()
                        request("exec", command(token), "srq-first")
                        request("exec", command(token, "second"), "srq-second")
                        when (stop) {
                            "cancel" -> request("cancel", JSONObject().put("exec_id", "step"))
                            "release" -> request("release", JSONObject().put("grant", token))
                            "withdraw" -> link.withdraw("c", "srq-first")
                            "lock" -> checkNotNull(locked).invoke()
                            "detach" -> link.detach("c")
                            "roster" -> {
                                roster.restrict(listOf("lily"))
                                roster.retain(listOf("lily", "rose"))
                            }
                        }
                        assertFalse(checkNotNull(canContinue).invoke())
                        runCurrent()
                        val replies = List(if (stop == "cancel" || stop == "release") 3 else 2) { response() }
                        for (id in listOf("srq-first", "srq-second")) {
                            val response = replies.single { it.getString("id") == id }
                            assertEquals(4403, response.getJSONObject("error").getInt("code"))
                        }
                        request("exec", command(token, "restart"))
                        assertEquals(4403, error())
                        assertEquals(0, actions.get())
                        assertEquals(0, receipts.get())
                    }
                } finally {
                    client.link.close()
                    runCurrent()
                }
            }
        }

    @Test
    fun anEarlyCancellationOnlyBlocksTheOriginalTurnAndTheIntendedAction() =
        verify {
            val token = grant()
            request("cancel", JSONObject().put("exec_id", "step"))
            assertFalse(result().getBoolean("cancelled"))
            request("exec", command(token))
            assertEquals(4403, error())
            request("cancel", JSONObject().put("exec_id", "another").put("profile", "lily"))
            assertEquals(4403, error())
            request("exec", command(token, "another"))
            assertEquals("ok", result().getString("output"))
            run = NativeAdmission("B", 2)
            val fresh = grant()
            request("exec", command(fresh))
            assertEquals("ok", result().getString("output"))
            assertEquals(2, actions.get())
        }

    @Test
    fun withdrawingTheOriginalAuthorizationRevokesAnAlreadyIssuedGrant() =
        verify {
            request("authorize", auth(), "srq-authorization")
            val token = result().getString("grant")
            link.withdraw("other", "srq-authorization")
            assertTrue(checkNotNull(canContinue).invoke())
            link.withdraw("c", "srq-authorization")
            request("exec", command(token))
            assertEquals(4403, error())
            assertEquals(0, actions.get())
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun withdrawWithExactMethodCancelsMatchingPendingAndRevokesAuthorizeGrant() =
        runTest {
            val client = Client(this, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                with(client) {
                    decision = CompletableDeferred()
                    request("authorize", auth("call-pending"), "srq-exact-auth-pending")
                    runCurrent()
                    assertTrue(asked.isCompleted)
                    link.withdraw("c", "srq-exact-auth-pending", plugin = false, method = "device.authorize")
                    runCurrent()
                    val pendingErr = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-exact-auth-pending", pendingErr.getString("id"))
                    assertEquals(4403, pendingErr.getJSONObject("error").getInt("code"))

                    decision = null
                    allow = true
                    request("authorize", auth("call-grant"), "srq-exact-auth-grant")
                    runCurrent()
                    val revokedGrant =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")
                    link.withdraw("c", "srq-exact-auth-grant", plugin = false, method = "device.authorize")
                    assertFalse(checkNotNull(canContinue).invoke())
                    request("exec", command(revokedGrant, "exec-revoked"), "srq-exec-revoked")
                    runCurrent()
                    val revokedErr = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-exec-revoked", revokedErr.getString("id"))
                    assertEquals(4403, revokedErr.getJSONObject("error").getInt("code"))

                    request("authorize", auth("call-exec"), "srq-auth-for-exec")
                    runCurrent()
                    val execGrant =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")
                    request("exec", command(execGrant, "exec-exact"), "srq-exact-exec")
                    link.withdraw("c", "srq-exact-exec", plugin = false, method = "device.exec")
                    assertFalse(checkNotNull(canContinue).invoke())
                    runCurrent()
                    val execErr = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-exact-exec", execErr.getString("id"))
                    assertEquals(4403, execErr.getJSONObject("error").getInt("code"))
                    assertEquals(0, actions.get())
                }
            } finally {
                client.link.close()
                runCurrent()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun withdrawWithStaleDeviceExecDoesNotCancelPendingAuthorizeOrRevokeGrant() =
        runTest {
            val client = Client(this, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                with(client) {
                    decision = CompletableDeferred()
                    request("authorize", auth("call-stale-pending"), "srq-stale-exec-pending")
                    runCurrent()
                    assertTrue(asked.isCompleted)

                    link.withdraw("c", "srq-stale-exec-pending", plugin = false, method = "device.exec")
                    runCurrent()
                    assertTrue(outputs.tryReceive().isFailure)

                    decision?.complete(true)
                    runCurrent()
                    val grant =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")

                    link.withdraw("c", "srq-stale-exec-pending", plugin = false, method = "device.exec")
                    link.withdraw("c", "srq-stale-exec-pending", plugin = false, method = "device.cancel")
                    link.withdraw("c", "srq-stale-exec-pending", plugin = false, method = "device.release")
                    assertTrue(checkNotNull(canContinue).invoke())

                    request("exec", command(grant, "exec-after-stale"), "srq-after-stale")
                    runCurrent()
                    val execReply = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-after-stale", execReply.getString("id"))
                    assertEquals("ok", execReply.getJSONObject("result").getString("output"))
                    assertEquals(1, actions.get())
                }
            } finally {
                client.link.close()
                runCurrent()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun withdrawWithStaleDeviceAuthorizeDoesNotCancelPendingDeviceExec() =
        runTest {
            val client = Client(this, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                with(client) {
                    request("authorize", auth("call-exec-keep"), "srq-auth-keep")
                    runCurrent()
                    val token =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")

                    wait = CompletableDeferred()
                    request("exec", command(token, "exec-keep"), "srq-reused-exec")
                    link.withdraw("c", "srq-reused-exec", plugin = false, method = "device.authorize")
                    runCurrent()
                    assertTrue(began.isCompleted)
                    assertTrue(checkNotNull(canContinue).invoke())

                    link.withdraw("c", "srq-reused-exec", plugin = false, method = "device.authorize")
                    runCurrent()
                    assertTrue(outputs.tryReceive().isFailure)

                    wait?.complete(Unit)
                    runCurrent()
                    val execReply = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-reused-exec", execReply.getString("id"))
                    assertEquals("ok", execReply.getJSONObject("result").getString("output"))
                    assertEquals(1, actions.get())
                }
            } finally {
                client.link.close()
                runCurrent()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun withdrawWithNullMethodPreservesUntypedCancelAndGrantRevocation() =
        runTest {
            val client = Client(this, dispatcher = StandardTestDispatcher(testScheduler))
            try {
                with(client) {
                    decision = CompletableDeferred()
                    request("authorize", auth("call-null-auth"), "srq-null-auth")
                    runCurrent()
                    assertTrue(asked.isCompleted)
                    link.withdraw("c", "srq-null-auth", plugin = false, method = null)
                    runCurrent()
                    val authErr = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-null-auth", authErr.getString("id"))
                    assertEquals(4403, authErr.getJSONObject("error").getInt("code"))

                    decision = null
                    allow = true
                    request("authorize", auth("call-null-grant"), "srq-null-grant")
                    runCurrent()
                    val revokedToken =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")
                    link.withdraw("c", "srq-null-grant", plugin = false, method = null)
                    assertFalse(checkNotNull(canContinue).invoke())
                    request("exec", command(revokedToken, "exec-null-1"), "srq-null-after")
                    runCurrent()
                    val afterErr = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-null-after", afterErr.getString("id"))
                    assertEquals(4403, afterErr.getJSONObject("error").getInt("code"))

                    request("authorize", auth("call-null-exec"), "srq-null-auth-2")
                    runCurrent()
                    val execToken =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")
                    request("exec", command(execToken, "exec-null-2"), "srq-null-exec")
                    link.withdraw("c", "srq-null-exec", plugin = false, method = null)
                    assertFalse(checkNotNull(canContinue).invoke())
                    runCurrent()
                    val execErr = outputs.tryReceive().getOrThrow()
                    assertEquals("srq-null-exec", execErr.getString("id"))
                    assertEquals(4403, execErr.getJSONObject("error").getInt("code"))
                    assertEquals(0, actions.get())
                }
            } finally {
                client.link.close()
                runCurrent()
            }
        }

    @Test
    fun aTurnReplacedDuringTheLastProviderCheckCannotReceiveTheReadResult() =
        verify {
            val token = grant()
            onCurrent = { if (receipts.get() > 0) run = NativeAdmission("replacement", 2) }
            request("exec", command(token))
            assertEquals(4403, error())
            assertEquals(1, actions.get())
        }

    @Test
    fun calendarOnlyAccessHasValidDeviceIdWithoutDeclaringDeviceBridgeOrFileTools() {
        val roster = PhoneProfileGrants().apply { retain(listOf("rose")) }
        val period = roster.capture("rose")
        val subject = MobileGrantSubject("https://phone.local", "acct-1", "cal-dev-1", "rose")
        val nowMs = 1_767_000_000_000L
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        store.upsert(
            MobileCapabilityGrant(
                grantId = "cal-only-grant",
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
            ),
        )
        val resolved = resolveActiveCalendarSubject("acct-1", "rose", "https://phone.local", store, nowMs)
        assertEquals(subject, resolved)
        val access =
            PhoneBridgeAccess(
                folder = null,
                computer = null,
                profileAccess = period,
                calendarDeviceId = calendarDeviceIdForSubject(checkNotNull(resolved)),
            )
        assertEquals("cal-dev-1", access.deviceId)
        assertTrue(access.hasCalendar)
        assertFalse(access.hasDeviceBridge)
        val protocol = PhoneProtocol(true, true, true, allowlist = true)
        val refused =
            runCatching { protocol.describe(access, "rose") }.exceptionOrNull()
        assertTrue(refused is IllegalStateException)

        // Unpaired on-device calendar-only subject helper matches resolveActiveCalendarSubject identically.
        val emptyStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        val provisioned =
            resolveLocalCalendarGrantSubject(
                owner = "acct-new",
                profile = "rose",
                serverOrigin = "https://phone.local/",
                store = emptyStore,
                nowWallMs = nowMs,
            )
        assertEquals("https://phone.local", provisioned.normalizedOrigin)
        assertEquals("acct-new", provisioned.accountIdentity)
        assertEquals("rose", provisioned.botProfile)
        assertTrue(provisioned.deviceId.length == 32)
        // Re-running is deterministic and matches resolveActiveCalendarSubject after a local calendar grant is saved.
        emptyStore.upsert(
            MobileCapabilityGrant(
                grantId = "unpaired-cal-grant",
                subject = provisioned,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        assertEquals(
            provisioned,
            resolveActiveCalendarSubject(
                owner = "acct-new",
                profile = "rose",
                serverOrigin = "https://phone.local",
                store = emptyStore,
                nowWallMs = nowMs,
                localCalendarHandlerEnabled = true,
            ),
        )
        assertEquals(
            provisioned,
            resolveLocalCalendarGrantSubject(
                owner = "acct-new",
                profile = "rose",
                serverOrigin = "https://phone.local",
                store = emptyStore,
                nowWallMs = nowMs,
            ),
        )
        assertNull(
            resolveActiveCalendarSubject(
                owner = "acct-new",
                profile = "rose",
                serverOrigin = "https://phone.local",
                store = emptyStore,
                nowWallMs = nowMs,
                localCalendarHandlerEnabled = false,
            ),
        )
    }

    @Test
    fun unpairedLocalCalendarGrantConsolidatesIntoPairedSubjectWithoutSplitBrainOrCrossOriginLeak() {
        val nowMs = 1_767_000_000_000L
        val owner = "acct-journey"
        val profile = "rose"
        val localOrigin = "https://phone.local"
        val otherOrigin = "https://other.example"
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        val coordinator = MobileExecutionCoordinator(store, clockWallMs = { nowMs })

        // 1. Unpaired local-calendar grant + an unrelated grant on a different origin.
        val fallbackSubject = localCalendarFallbackSubject(owner, profile, localOrigin)
        val otherOriginSubject = localCalendarFallbackSubject(owner, profile, otherOrigin)
        store.upsert(
            MobileCapabilityGrant(
                grantId = "local-pre-pair",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "other-origin-cal",
                subject = otherOriginSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-other"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        assertEquals(
            fallbackSubject,
            resolveActiveCalendarSubject(owner, profile, localOrigin, store, nowMs, localCalendarHandlerEnabled = true),
        )

        // 2. First pair occurs with a distinct deviceId and its own calendar grant.
        val pairedSubject = MobileGrantSubject(localOrigin, owner, "paired-dev-99", profile)
        store.upsert(
            MobileCapabilityGrant(
                grantId = "paired-cal-1",
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.DELETE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        // Before consolidation runs, resolveActiveCalendarSubject must NOT return null (no singleOrNull split-brain).
        assertEquals(
            pairedSubject,
            resolveActiveCalendarSubject(owner, profile, localOrigin, store, nowMs, localCalendarHandlerEnabled = true),
        )

        // Consolidate pre-existing fallback calendar grant into pairedSubject.
        val expectedMovedId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "local-pre-pair")
        val migrated = consolidateLocalCalendarGrantsIntoEnrolled(store, coordinator, pairedSubject, nowMs)
        assertEquals(1, migrated)
        assertTrue(store.activeGrantsFor(fallbackSubject, nowMs).isEmpty())
        val pairedGrants = store.activeGrantsFor(pairedSubject, nowMs)
        assertEquals(setOf(expectedMovedId, "paired-cal-1"), pairedGrants.mapTo(mutableSetOf()) { it.grantId })
        val movedGrant = pairedGrants.single { it.grantId == expectedMovedId }
        assertTrue(movedGrant.localCalendarMutationsGranted)
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, movedGrant.confirmationMode)
        // Zero cross-origin leak: other.example grant stays untouched.
        assertEquals(1, store.activeGrantsFor(otherOriginSubject, nowMs).size)

        // 3. Revoke all on pairedSubject removes both the migrated pre-existing grant and the newly paired grant.
        coordinator.revokeSubject(pairedSubject, nowMs + 10L)
        assertTrue(store.activeGrantsFor(pairedSubject, nowMs + 10L).isEmpty())
        assertTrue(store.activeGrantsFor(fallbackSubject, nowMs + 10L).isEmpty())
        assertNull(
            resolveActiveCalendarSubject(owner, profile, localOrigin, store, nowMs + 10L, localCalendarHandlerEnabled = true),
        )
        // Other-origin grant still intact.
        assertEquals(1, store.activeGrantsFor(otherOriginSubject, nowMs + 10L).size)

        // 4. Reopen consolidation is idempotent and never revives revoked grants.
        assertEquals(0, consolidateLocalCalendarGrantsIntoEnrolled(store, coordinator, pairedSubject, nowMs + 20L))
        assertTrue(store.activeGrantsFor(pairedSubject, nowMs + 20L).isEmpty())
        assertEquals(1, store.activeGrantsFor(otherOriginSubject, nowMs + 20L).size)
    }

    @Test
    fun consolidateLocalCalendarGrantsPreservesDenyAndResolvesCollidingGrantId() {
        val nowMs = 1_767_000_000_000L
        val owner = "acct-collision"
        val profile = "rose"
        val localOrigin = "https://phone.local"
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        val coordinator = MobileExecutionCoordinator(store, clockWallMs = { nowMs })
        val fallbackSubject = localCalendarFallbackSubject(owner, profile, localOrigin)
        val pairedSubject = MobileGrantSubject(localOrigin, owner, "paired-dev-100", profile)

        store.upsert(
            MobileCapabilityGrant(
                grantId = "shared-cal-id",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-legacy"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "legacy-deny",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.DELETE),
                dataScope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = nowMs - 1_500L,
                localCalendarMutationsGranted = true,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "shared-cal-id",
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("cal-paired"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
            ),
        )

        val migrated = consolidateLocalCalendarGrantsIntoEnrolled(store, coordinator, pairedSubject, nowMs)
        assertEquals(2, migrated)
        assertTrue(store.activeGrantsFor(fallbackSubject, nowMs).isEmpty())
        val migratedId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "shared-cal-id")
        val migratedDenyId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "legacy-deny")
        val pairedGrants = store.activeGrantsFor(pairedSubject, nowMs)
        assertEquals(setOf("shared-cal-id", migratedId, migratedDenyId), pairedGrants.mapTo(mutableSetOf()) { it.grantId })
        assertEquals(setOf("cal-paired"), pairedGrants.single { it.grantId == "shared-cal-id" }.dataScope.calendarIds)
        assertEquals(setOf("cal-legacy"), pairedGrants.single { it.grantId == migratedId }.dataScope.calendarIds)
        assertEquals(MobileGrantDuration.DENY, pairedGrants.single { it.grantId == migratedDenyId }.duration)

        // Revoking pairedSubject clears original, renamed collision, and DENY grants together.
        coordinator.revokeSubject(pairedSubject, nowMs + 10L)
        assertTrue(store.activeGrantsFor(pairedSubject, nowMs + 10L).isEmpty())
        assertEquals(0, consolidateLocalCalendarGrantsIntoEnrolled(store, coordinator, pairedSubject, nowMs + 20L))
    }

    @Test
    fun resolveActiveCalendarSubjectFailsClosedOnBidirectionalDenyAndIgnoresStaleThirdDevice() {
        val nowMs = 1_767_000_000_000L
        val owner = "acct-bidir"
        val profile = "rose"
        val localOrigin = "https://phone.local"
        val fallbackSubject = localCalendarFallbackSubject(owner, profile, localOrigin)
        val pairedSubject = MobileGrantSubject(localOrigin, owner, "paired-active", profile)
        val staleThird = MobileGrantSubject(localOrigin, owner, "stale-third-dev", profile)

        // Case A: unpaired DENY + paired ALLOW must fail closed before UI opens.
        val storeA = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        storeA.upsert(
            MobileCapabilityGrant(
                grantId = "fb-deny",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.CREATE),
                dataScope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        storeA.upsert(
            MobileCapabilityGrant(
                grantId = "paired-allow",
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
            ),
        )
        assertNull(
            resolveActiveCalendarSubject(
                owner,
                profile,
                localOrigin,
                storeA,
                nowMs,
                localCalendarHandlerEnabled = true,
                preferredDeviceId = pairedSubject.deviceId,
            ),
        )
        assertNull(
            resolveActiveCalendarSubject(owner, profile, localOrigin, storeA, nowMs, localCalendarHandlerEnabled = true),
        )

        // Case B: unpaired ALLOW + paired DENY must also fail closed before UI opens.
        val storeB = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        storeB.upsert(
            MobileCapabilityGrant(
                grantId = "fb-allow",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        storeB.upsert(
            MobileCapabilityGrant(
                grantId = "paired-deny",
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.CREATE),
                dataScope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = nowMs - 1_000L,
            ),
        )
        assertNull(
            resolveActiveCalendarSubject(
                owner,
                profile,
                localOrigin,
                storeB,
                nowMs,
                localCalendarHandlerEnabled = true,
                preferredDeviceId = pairedSubject.deviceId,
            ),
        )
        assertNull(
            resolveActiveCalendarSubject(owner, profile, localOrigin, storeB, nowMs, localCalendarHandlerEnabled = true),
        )

        // Case C: preferredDeviceId prevents selecting a stale third deviceId.
        val storeC = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        storeC.upsert(
            MobileCapabilityGrant(
                grantId = "stale-allow",
                subject = staleThird,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 3_000L,
            ),
        )
        assertNull(
            resolveActiveCalendarSubject(
                owner,
                profile,
                localOrigin,
                storeC,
                nowMs,
                localCalendarHandlerEnabled = true,
                preferredDeviceId = pairedSubject.deviceId,
            ),
        )
        storeC.upsert(
            MobileCapabilityGrant(
                grantId = "paired-allow-c",
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
            ),
        )
        assertEquals(
            pairedSubject,
            resolveActiveCalendarSubject(
                owner,
                profile,
                localOrigin,
                storeC,
                nowMs,
                localCalendarHandlerEnabled = true,
                preferredDeviceId = pairedSubject.deviceId,
            ),
        )
    }

    @Test
    fun consolidateLocalCalendarGrantsSkipsRevokedCollisionTombstoneAndHandlesMultipleFallbackGrants() {
        val nowMs = 1_767_000_000_000L
        val owner = "acct-tombstone"
        val profile = "rose"
        val localOrigin = "https://phone.local"
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        val fallbackSubject = localCalendarFallbackSubject(owner, profile, localOrigin)
        val pairedSubject = MobileGrantSubject(localOrigin, owner, "paired-tomb", profile)
        val baseCollisionId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "dup-id")
        val secondMigratedId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "fb-second")

        // Seed active "dup-id" + revoked tombstone matching the deterministic migrated ID on pairedSubject.
        store.upsert(
            MobileCapabilityGrant(
                grantId = "dup-id",
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("cal-paired"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 4_000L,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = baseCollisionId,
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("cal-old"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 3_500L,
            ),
        )
        store.revokeGrant(pairedSubject, baseCollisionId, nowMs - 3_000L)

        // Multiple active calendar grants on fallbackSubject (including colliding "dup-id" and a second grant).
        store.upsert(
            MobileCapabilityGrant(
                grantId = "dup-id",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-fb-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "fb-second",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-fb-2"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_500L,
            ),
        )
        assertEquals(2, store.activeGrantsFor(fallbackSubject, nowMs).size)

        // Revoked deterministic target must NOT be resurrected; legacy "dup-id" is cleaned up while "fb-second" migrates.
        val migrated = consolidateLocalCalendarGrantsIntoEnrolled(store, coordinator = null, pairedSubject, nowMs)
        assertEquals(1, migrated)
        assertTrue(store.activeGrantsFor(fallbackSubject, nowMs).isEmpty())
        val pairedGrants = store.activeGrantsFor(pairedSubject, nowMs)
        assertEquals(
            setOf("dup-id", secondMigratedId),
            pairedGrants.mapTo(mutableSetOf()) { it.grantId },
        )
        assertEquals(setOf("cal-fb-2"), pairedGrants.single { it.grantId == secondMigratedId }.dataScope.calendarIds)
        assertTrue(store.grantById(pairedSubject, baseCollisionId)?.isRevoked == true)
    }

    @Test
    fun localCalendarConsolidationIsReadOnlyOnProbeIdempotentUnderMidExitConcurrencyAndRevoke() {
        val nowMs = 1_767_000_000_000L
        val owner = "acct-idempotent"
        val profile = "rose"
        val localOrigin = "https://phone.local"
        val fallbackSubject = localCalendarFallbackSubject(owner, profile, localOrigin)
        val pairedSubject = MobileGrantSubject(localOrigin, owner, "paired-idem-1", profile)

        // 1. Pure read-only probe mutates zero grants on either subject.
        val probeStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        probeStore.upsert(
            MobileCapabilityGrant(
                grantId = "fb-probe",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        assertEquals(
            fallbackSubject,
            resolveActiveCalendarSubject(
                owner,
                profile,
                localOrigin,
                probeStore,
                nowMs,
                localCalendarHandlerEnabled = true,
                preferredDeviceId = pairedSubject.deviceId,
            ),
        )
        assertEquals(1, probeStore.activeGrantsFor(fallbackSubject, nowMs).size)
        assertTrue(probeStore.grantsFor(pairedSubject, includeInactive = true, nowWallMs = nowMs).isEmpty())

        // 2. Repeat open (consolidate called 3x) yields exactly 1 grant with zero duplication.
        assertEquals(1, consolidateLocalCalendarGrantsIntoEnrolled(probeStore, coordinator = null, pairedSubject, nowMs))
        assertEquals(0, consolidateLocalCalendarGrantsIntoEnrolled(probeStore, coordinator = null, pairedSubject, nowMs + 1L))
        assertEquals(0, consolidateLocalCalendarGrantsIntoEnrolled(probeStore, coordinator = null, pairedSubject, nowMs + 2L))
        val targetProbeId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "fb-probe")
        assertEquals(listOf(targetProbeId), probeStore.activeGrantsFor(pairedSubject, nowMs + 2L).map { it.grantId })
        assertTrue(probeStore.activeGrantsFor(fallbackSubject, nowMs + 2L).isEmpty())

        // 3. Mid-exit crash recovery: active targetGrantId already exists while legacy grant is still active.
        val midExitStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        val midExitTargetId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "fb-mid")
        midExitStore.upsert(
            MobileCapabilityGrant(
                grantId = "fb-mid",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-m"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        midExitStore.upsert(
            MobileCapabilityGrant(
                grantId = midExitTargetId,
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-m"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
            ),
        )
        assertEquals(0, consolidateLocalCalendarGrantsIntoEnrolled(midExitStore, coordinator = null, pairedSubject, nowMs))
        assertTrue(midExitStore.activeGrantsFor(fallbackSubject, nowMs).isEmpty())
        assertEquals(listOf(midExitTargetId), midExitStore.activeGrantsFor(pairedSubject, nowMs).map { it.grantId })

        // 4. Concurrent race: 8 threads consolidating simultaneously produce exactly 1 active grant.
        val raceStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        raceStore.upsert(
            MobileCapabilityGrant(
                grantId = "fb-race",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-r"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val go = CountDownLatch(1)
        val done = CountDownLatch(8)
        val totalMigrated = AtomicInteger(0)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        try {
            repeat(8) {
                pool.submit {
                    ready.countDown()
                    try {
                        go.await(5, TimeUnit.SECONDS)
                        totalMigrated.addAndGet(
                            consolidateLocalCalendarGrantsIntoEnrolled(raceStore, coordinator = null, pairedSubject, nowMs),
                        )
                    } catch (err: Throwable) {
                        errors.add(err)
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
        assertEquals(1, totalMigrated.get())
        val raceTargetId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "fb-race")
        assertEquals(listOf(raceTargetId), raceStore.activeGrantsFor(pairedSubject, nowMs).map { it.grantId })
        assertTrue(raceStore.activeGrantsFor(fallbackSubject, nowMs).isEmpty())

        // 5. Revoke-never-resurrects: even if a stale legacy copy with the same sourceGrantId remains active.
        val revokeStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        val revokeTargetId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "fb-rev")
        revokeStore.upsert(
            MobileCapabilityGrant(
                grantId = "fb-rev",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-v"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        assertEquals(1, consolidateLocalCalendarGrantsIntoEnrolled(revokeStore, coordinator = null, pairedSubject, nowMs))
        revokeStore.revokeGrant(pairedSubject, revokeTargetId, nowMs + 10L)
        // Simulate a stale legacy row with the same sourceGrantId in a second store with the revoked tombstone.
        val staleStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        staleStore.upsert(
            MobileCapabilityGrant(
                grantId = "fb-rev",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-v"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        staleStore.upsert(
            MobileCapabilityGrant(
                grantId = revokeTargetId,
                subject = pairedSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-v"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 2_000L,
            ),
        )
        staleStore.revokeGrant(pairedSubject, revokeTargetId, nowMs + 10L)
        assertEquals(0, consolidateLocalCalendarGrantsIntoEnrolled(staleStore, coordinator = null, pairedSubject, nowMs + 20L))
        assertTrue(staleStore.activeGrantsFor(pairedSubject, nowMs + 20L).isEmpty())
        assertTrue(staleStore.activeGrantsFor(fallbackSubject, nowMs + 20L).isEmpty())

        // 6. Re-grant after revoke with a new grantId migrates cleanly (1 active).
        staleStore.upsert(
            MobileCapabilityGrant(
                grantId = "fb-rev-new",
                subject = fallbackSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-v2"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs + 30L,
            ),
        )
        assertEquals(1, consolidateLocalCalendarGrantsIntoEnrolled(staleStore, coordinator = null, pairedSubject, nowMs + 40L))
        val newTargetId = deterministicMigratedCalendarGrantId(fallbackSubject.deviceId, "fb-rev-new")
        assertEquals(listOf(newTargetId), staleStore.activeGrantsFor(pairedSubject, nowMs + 40L).map { it.grantId })
        assertTrue(staleStore.activeGrantsFor(fallbackSubject, nowMs + 40L).isEmpty())
    }

    @Test
    fun calendarPluginRequestLifecycleAndIndependentRevocation() =
        runBlocking {
            val roster = PhoneProfileGrants().apply { retain(listOf("rose")) }
            val period = roster.capture("rose")
            val subject = MobileGrantSubject("https://phone.local", "acct-1", "cal-dev-1", "rose")
            val events = linkedMapOf<String, String>()
            val outputs = Channel<JSONObject>(32)
            var calendarOn = true
            var folderOn = false
            var inForeground = true
            val seenForeground = mutableListOf<Boolean>()
            val seenUnlocked = mutableListOf<Boolean>()
            var throwUnexpected = false
            var simulateLockedPolicyDeny = false
            val calendarHandler: suspend (LocalCalendarOwnership, JSONObject, () -> Boolean) -> LocalCalendarResponse =
                { ownership, req, _ ->
                    if (throwUnexpected) throw IllegalStateException("simulated provider crash")
                    seenForeground.add(ownership.inForeground)
                    seenUnlocked.add(ownership.screenUnlocked)
                    if (!ownership.screenUnlocked && simulateLockedPolicyDeny) {
                        LocalCalendarResponse(
                            403,
                            JSONObject().put("error", "Locked denied by grant").put("code", "authorization_required"),
                        )
                    } else {
                        assertEquals(subject, ownership.subject)
                        assertEquals("A", ownership.taskId)
                        assertEquals("c", ownership.sessionId)
                        assertEquals(LocalCalendarBridgeProtocol.CHANNEL, ownership.channel)
                        when (req.getString("action")) {
                            "create" -> {
                                events["e-1"] = req.getString("title")
                                LocalCalendarResponse(
                                    200,
                                    JSONObject()
                                        .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                                        .put("reminder_owner", LocalCalendarBridgeProtocol.REMINDER_OWNER)
                                        .put("created", true)
                                        .put("event_id", "e-1"),
                                )
                            }
                            "delete" -> {
                                events.remove(req.getString("event_id"))
                                LocalCalendarResponse(
                                    200,
                                    JSONObject()
                                        .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                                        .put("reminder_owner", LocalCalendarBridgeProtocol.REMINDER_OWNER)
                                        .put("deleted", true)
                                        .put("silent", true),
                                )
                            }
                            else -> LocalCalendarResponse(400, JSONObject().put("error", "bad"))
                        }
                    }
                }

            fun makeBridge(
                hasFolder: Boolean,
                hasCalendar: Boolean,
                unlocked: Boolean = true,
                hasCalendarSupport: Boolean = hasCalendar,
            ): PhoneBridge =
                PhoneBridge(
                    device = "cal-dev-1",
                    profile = "rose",
                    protocol = PhoneProtocol(hasFolder, hasFolder, hasFolder, allowlist = hasFolder),
                    parent = this,
                    phoneLock =
                        object : PhoneLock {
                            override fun unlocked() = unlocked

                            override fun observe(onLock: () -> Unit) = AutoCloseable {}
                        },
                    profileAccess = period,
                    current = { true },
                    scope = { if (it == "c") PhoneCallScope(it, "epoch", NativeAdmission("A", 1)) else null },
                    canWrite = false,
                    approve = { _, _ -> true },
                    onPhone = { _, _, _ -> {} },
                    clock = { 0L },
                    create = { _, _, _ ->
                        object : PhoneExecution {
                            override suspend fun execute(
                                command: String,
                                cwd: String?,
                                input: String?,
                                seconds: Int,
                            ) = deviceOutput("folder-ok", 0, false)

                            override suspend fun dispose() = Unit
                        }
                    },
                    send = { outputs.trySend(it) },
                    deviceBridgeEnabled = hasFolder,
                    calendarEnabled = hasCalendar,
                    calendarHandler = if (hasCalendarSupport) calendarHandler else null,
                    calendarSubject = { if (calendarOn) subject else null },
                    inForegroundProvider = { inForeground },
                )

            fun pluginFrame(
                id: String,
                action: String,
                profile: String? = null,
            ): JSONObject =
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", "plugin.request")
                    .put(
                        "params",
                        JSONObject()
                            .put("session_id", "c")
                            .put("plugin", LocalCalendarBridgeProtocol.PLUGIN_ID)
                            .put("name", LocalCalendarBridgeProtocol.CLIENT_REQUEST_NAME)
                            .apply { if (profile != null) put("profile", profile) }
                            .put(
                                "payload",
                                JSONObject()
                                    .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                                    .put("call_id", "call-$id")
                                    .put("idempotency_key", "idem-$id")
                                    .put("request", JSONObject().put("action", action).put("title", "Meet").put("event_id", "e-1")),
                            ),
                    )

            // (a) Calendar-only: plugin.request succeeds (with omitted profile, matching session_plugin_rpc.py:95),
            // live inForeground is forwarded, mismatched profile / missing subject return explicit auth denials
            // (not JSON-RPC errors that collapse into reason="failed"), and device.authorize / device.calendar are refused.
            val calOnly = makeBridge(hasFolder = false, hasCalendar = true)
            try {
                calOnly.receivePluginRequest(pluginFrame("srq-cal-1", "create"))
                val created = withTimeout(4000) { outputs.receive() }
                assertTrue(created.getJSONObject("result").getBoolean("ok"))
                assertEquals("Meet", events["e-1"])
                assertEquals(listOf(true), seenForeground)

                inForeground = false
                calOnly.receivePluginRequest(pluginFrame("srq-cal-bg", "create"))
                val bgCreated = withTimeout(4000) { outputs.receive() }
                assertTrue(bgCreated.getJSONObject("result").getBoolean("ok"))
                assertEquals(listOf(true, false), seenForeground)
                inForeground = true

                calOnly.receivePluginRequest(pluginFrame("srq-cal-bad", "create", profile = "lily"))
                val badProfile = withTimeout(4000) { outputs.receive() }
                assertEquals(4403, badProfile.getJSONObject("error").getInt("code"))

                calendarOn = false
                calOnly.receivePluginRequest(pluginFrame("srq-cal-nosub", "create"))
                val noSubject = withTimeout(4000) { outputs.receive() }.getJSONObject("result")
                assertTrue(noSubject.getBoolean("ok"))
                assertEquals("authorization_revoked", noSubject.getJSONObject("value").getString("code"))
                calendarOn = true

                throwUnexpected = true
                calOnly.receivePluginRequest(pluginFrame("srq-cal-boom", "create"))
                assertEquals(4500, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))
                throwUnexpected = false

                calOnly.receive(
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "srq-file-deny")
                        .put("method", "device.authorize")
                        .put(
                            "params",
                            JSONObject()
                                .put("device_id", "cal-dev-1")
                                .put("session_id", "c")
                                .put("profile", "rose")
                                .put("tool", "read_file")
                                .put("summary", "read"),
                        ),
                )
                assertEquals(4403, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))
            } finally {
                calOnly.close()
            }

            // Locked phone forwards screenUnlocked=false to LocalCalendarBridge instead of blanket-blocking:
            // explicit allowScreenLocked grants succeed, while unlocked-only grants return authorization_required.
            val lockedCal = makeBridge(hasFolder = false, hasCalendar = true, unlocked = false)
            try {
                simulateLockedPolicyDeny = false
                lockedCal.receivePluginRequest(pluginFrame("srq-cal-lock-allow", "create"))
                val allowedRes = withTimeout(4000) { outputs.receive() }.getJSONObject("result")
                assertTrue(allowedRes.getBoolean("ok"))
                assertTrue(allowedRes.getJSONObject("value").getBoolean("created"))
                assertFalse(seenUnlocked.last())

                simulateLockedPolicyDeny = true
                lockedCal.receivePluginRequest(pluginFrame("srq-cal-lock-deny", "create"))
                val deniedRes = withTimeout(4000) { outputs.receive() }.getJSONObject("result")
                assertTrue(deniedRes.getBoolean("ok"))
                assertEquals("authorization_required", deniedRes.getJSONObject("value").getString("code"))
                assertFalse(seenUnlocked.last())
                simulateLockedPolicyDeny = false
            } finally {
                lockedCal.close()
            }

            // (b) Enable folder then revoke folder: calendar and existing event stay intact.
            folderOn = true
            val both = makeBridge(hasFolder = folderOn, hasCalendar = calendarOn)
            both.close()
            folderOn = false
            val afterFolderRevoked = makeBridge(hasFolder = folderOn, hasCalendar = calendarOn)
            try {
                assertEquals("Meet", events["e-1"])
                afterFolderRevoked.receivePluginRequest(pluginFrame("srq-cal-2", "delete"))
                val deleted = withTimeout(4000) { outputs.receive() }
                assertTrue(deleted.getJSONObject("result").getBoolean("ok"))
                assertTrue(events.isEmpty())
            } finally {
                afterFolderRevoked.close()
            }

            // (c) Folder + calendar -> revoke calendar only: calendar-capable bridge returns explicit authorization_revoked
            // (with in-app Hermes Android copy), non-calendar bridge declines (-32601), existing event remains intact,
            // legacy device.calendar returns -32601 (removed), and folder access works.
            events["e-keep"] = "Keep Me"
            calendarOn = false
            val noCalendarSupport = makeBridge(hasFolder = true, hasCalendar = false, hasCalendarSupport = false)
            try {
                noCalendarSupport.receivePluginRequest(pluginFrame("srq-cal-unsupported", "delete"))
                assertEquals(-32601, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))
            } finally {
                noCalendarSupport.close()
            }
            val folderOnly = makeBridge(hasFolder = true, hasCalendar = false, hasCalendarSupport = true)
            try {
                // Malformed (missing session_id), wrong profile, and inactive scope return 4403 (never authorization_revoked).
                val missingSid = JSONObject(pluginFrame("srq-cal-nosid", "delete").toString())
                missingSid.getJSONObject("params").remove("session_id")
                folderOnly.receivePluginRequest(missingSid)
                assertEquals(4403, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))

                folderOnly.receivePluginRequest(pluginFrame("srq-cal-bad-off", "delete", profile = "lily"))
                assertEquals(4403, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))

                val inactiveSid = JSONObject(pluginFrame("srq-cal-closed", "delete").toString())
                inactiveSid.getJSONObject("params").put("session_id", "closed-sid")
                folderOnly.receivePluginRequest(inactiveSid)
                assertEquals(4403, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))

                folderOnly.receivePluginRequest(pluginFrame("srq-cal-off", "delete"))
                val revokedVal =
                    withTimeout(4000) { outputs.receive() }
                        .getJSONObject("result")
                        .getJSONObject("value")
                assertEquals("authorization_revoked", revokedVal.getString("code"))
                assertTrue(revokedVal.getString("error").contains("in-app calendar authorization"))

                // Replayed request ID returns 4403 (never authorization_revoked).
                folderOnly.receivePluginRequest(pluginFrame("srq-cal-off", "delete"))
                assertEquals(4403, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))
                folderOnly.receive(
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "srq-devcal-off")
                        .put("method", "device.calendar")
                        .put(
                            "params",
                            JSONObject()
                                .put("device_id", "cal-dev-1")
                                .put("session_id", "c")
                                .put("profile", "rose"),
                        ),
                )
                assertEquals(-32601, withTimeout(4000) { outputs.receive() }.getJSONObject("error").getInt("code"))
                folderOnly.receive(
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "srq-folder-auth")
                        .put("method", "device.authorize")
                        .put(
                            "params",
                            JSONObject()
                                .put("device_id", "cal-dev-1")
                                .put("session_id", "c")
                                .put("profile", "rose")
                                .put("tool", "read_file")
                                .put("summary", "read"),
                        ),
                )
                val folderGrant = withTimeout(4000) { outputs.receive() }.getJSONObject("result").getString("grant")
                folderOnly.receive(
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "srq-folder-exec")
                        .put("method", "device.exec")
                        .put(
                            "params",
                            JSONObject()
                                .put("device_id", "cal-dev-1")
                                .put("session_id", "c")
                                .put("profile", "rose")
                                .put("grant", folderGrant)
                                .put("exec_id", "e-read")
                                .put("command", "pwd"),
                        ),
                )
                assertEquals("folder-ok", withTimeout(4000) { outputs.receive() }.getJSONObject("result").getString("output"))
                assertEquals("Keep Me", events["e-keep"])
            } finally {
                folderOnly.close()
            }
        }

    @Test
    fun committedOnceUpdateSurvivesSelfConsumptionCloseAndSecondCallIsRevoked() =
        runBlocking {
            val nowMs = 1_767_000_000_000L
            val subject = MobileGrantSubject("https://phone.local", "acct-once", "cal-once-dev", "rose")
            val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "once-update-1",
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(calendarIds = setOf("1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.ONCE,
                    createdAtWallMs = nowMs - 1_000L,
                    localCalendarMutationsGranted = true,
                ),
            )
            val cal = MobileCalendarInfo("1", 1L, "工作", "", "LOCAL", writable = true, primary = false)
            val start = Instant.parse("2026-12-30T01:00:00Z")
            val end = Instant.parse("2026-12-30T02:00:00Z")
            var storedEvent =
                MobileCalendarEventRecord(
                    id = "e-1",
                    calendarId = "1",
                    title = "Old Meet",
                    start = start,
                    end = end,
                    timezone = "Asia/Shanghai",
                )
            val backend =
                object : CalendarProviderBackend {
                    override fun hasReadPermission() = true

                    override fun hasWritePermission() = true

                    override fun listCalendars(includeReadOnly: Boolean) = listOf(cal)

                    override fun queryEvents(
                        calendarIds: Set<String>,
                        start: Instant,
                        end: Instant,
                        zone: ZoneId,
                    ) = listOf(storedEvent)

                    override fun getEventById(eventId: String) = storedEvent.takeIf { it.id == eventId }

                    override fun createEvent(input: MobileCalendarCreateInput) = throw UnsupportedOperationException()

                    override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord {
                        storedEvent = storedEvent.copy(title = input.title ?: storedEvent.title)
                        return storedEvent
                    }

                    override fun deleteEvent(eventId: String) = false
                }
            val handler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = store,
                    policyEngine = MobileGrantPolicyEngine(store),
                    ledger = InMemoryLocalCalendarIdempotencyLedger(),
                    wallClock = { nowMs },
                    zoneProvider = { ZoneId.of("Asia/Shanghai") },
                )
            val roster = PhoneProfileGrants().apply { retain(listOf("rose")) }
            val period = roster.capture("rose")
            val outputs = Channel<JSONObject>(8)
            var activeAccess = true
            var accountActive = true
            var activeSessionScope: PhoneCallScope? = PhoneCallScope("c", "epoch", NativeAdmission("A", 1))
            val bridge =
                PhoneBridge(
                    device = "cal-once-dev",
                    profile = "rose",
                    protocol = PhoneProtocol(false, false, false, allowlist = false),
                    parent = this,
                    phoneLock =
                        object : PhoneLock {
                            override fun unlocked() = true

                            override fun observe(onLock: () -> Unit) = AutoCloseable {}
                        },
                    profileAccess = period,
                    current = {
                        resolveActiveCalendarSubject(
                            subject.accountIdentity,
                            subject.botProfile,
                            subject.normalizedOrigin,
                            store,
                            nowMs,
                            localCalendarHandlerEnabled = true,
                            preferredDeviceId = subject.deviceId,
                        ) != null
                    },
                    scope = { if (it == "c") activeSessionScope else null },
                    canWrite = false,
                    approve = { _, _ -> true },
                    onPhone = { _, _, _ -> {} },
                    clock = { nowMs },
                    create = { _, _, _ -> throw AssertionError("no shell exec") },
                    send = { frame ->
                        // Mirror NativeGatewaySocket.kt: normal send drops once activePhoneAccess/profileAccess clears.
                        if (activeAccess && period.current) {
                            outputs.trySend(frame)
                        }
                    },
                    deviceBridgeEnabled = false,
                    calendarEnabled = true,
                    calendarHandler = handler::handleSuspending,
                    calendarSubject = {
                        resolveActiveCalendarSubject(
                            subject.accountIdentity,
                            subject.botProfile,
                            subject.normalizedOrigin,
                            store,
                            nowMs,
                            localCalendarHandlerEnabled = true,
                            preferredDeviceId = subject.deviceId,
                        )
                    },
                    inForegroundProvider = { true },
                    sendCommittedCalendar = { frame ->
                        if (accountActive) {
                            outputs.trySend(frame)
                        }
                    },
                    accountCurrent = { accountActive },
                )
            val sub =
                store.addListener { changed ->
                    if (changed == null || changed.matches(subject)) {
                        // Mirror live MainActivity -> updatePhoneAccess -> syncPhoneAccess -> revokePhoneAccess race.
                        activeAccess = false
                        roster.retain(emptyList())
                        bridge.close()
                    }
                }
            try {
                val frame =
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", "srq-once-update")
                        .put("method", "plugin.request")
                        .put(
                            "params",
                            JSONObject()
                                .put("session_id", "c")
                                .put("plugin", LocalCalendarBridgeProtocol.PLUGIN_ID)
                                .put("name", LocalCalendarBridgeProtocol.CLIENT_REQUEST_NAME)
                                .put(
                                    "payload",
                                    JSONObject()
                                        .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                                        .put("call_id", "call-once-1")
                                        .put("idempotency_key", "idem-once-1")
                                        .put(
                                            "request",
                                            JSONObject()
                                                .put("action", "update")
                                                .put("event_id", "e-1")
                                                .put("title", "Updated Meet"),
                                        ),
                                ),
                        )
                bridge.receivePluginRequest(frame)
                val first = withTimeout(4000) { outputs.receive() }
                assertTrue("Expected result frame, got $first", first.has("result"))
                val firstVal = first.getJSONObject("result").getJSONObject("value")
                assertTrue(firstVal.getBoolean("updated"))
                assertFalse(firstVal.optBoolean("outcome_unknown", false))
                assertEquals("Updated Meet", storedEvent.title)
                assertTrue(store.activeGrantsFor(subject, nowMs).isEmpty())

                // Subsequent call after ONCE consumption fails with explicit in-app authorization_revoked.
                val roster2 = PhoneProfileGrants().apply { retain(listOf("rose")) }
                val afterBridge =
                    PhoneBridge(
                        device = "cal-once-dev",
                        profile = "rose",
                        protocol = PhoneProtocol(false, false, false, allowlist = false),
                        parent = this,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                        profileAccess = roster2.capture("rose"),
                        current = { true },
                        scope = { if (it == "c") PhoneCallScope(it, "epoch", NativeAdmission("A", 1)) else null },
                        canWrite = false,
                        approve = { _, _ -> true },
                        onPhone = { _, _, _ -> {} },
                        clock = { nowMs },
                        create = { _, _, _ -> throw AssertionError("no shell exec") },
                        send = { outputs.trySend(it) },
                        deviceBridgeEnabled = false,
                        calendarEnabled = true,
                        calendarHandler = handler::handleSuspending,
                        calendarSubject = {
                            resolveActiveCalendarSubject(
                                subject.accountIdentity,
                                subject.botProfile,
                                subject.normalizedOrigin,
                                store,
                                nowMs,
                                localCalendarHandlerEnabled = true,
                                preferredDeviceId = subject.deviceId,
                            )
                        },
                        inForegroundProvider = { true },
                    )
                try {
                    val secondFrame =
                        JSONObject(frame.toString())
                            .put("id", "srq-once-update-2")
                            .apply {
                                getJSONObject("params")
                                    .getJSONObject("payload")
                                    .put("call_id", "call-once-2")
                                    .put("idempotency_key", "idem-once-2")
                            }
                    afterBridge.receivePluginRequest(secondFrame)
                    val secondVal =
                        withTimeout(4000) { outputs.receive() }
                            .getJSONObject("result")
                            .getJSONObject("value")
                    assertEquals("authorization_revoked", secondVal.getString("code"))
                    assertTrue(secondVal.getString("error").contains("in-app calendar authorization"))
                } finally {
                    afterBridge.close()
                }

                // Switched account mid-commit blocks even committed calendar replies (4403).
                val switchedOutputs = Channel<JSONObject>(4)
                val switchedCommitOutputs = Channel<JSONObject>(4)
                var switchedAccountOk = true
                val switchedRoster = PhoneProfileGrants().apply { retain(listOf("rose")) }
                val switchedBridge =
                    PhoneBridge(
                        device = "cal-once-dev",
                        profile = "rose",
                        protocol = PhoneProtocol(false, false, false, allowlist = false),
                        parent = this,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                        profileAccess = switchedRoster.capture("rose"),
                        current = { switchedAccountOk },
                        scope = { if (it == "c") activeSessionScope else null },
                        canWrite = false,
                        approve = { _, _ -> true },
                        onPhone = { _, _, _ -> {} },
                        clock = { nowMs },
                        create = { _, _, _ -> throw AssertionError("no shell exec") },
                        send = { switchedOutputs.trySend(it) },
                        deviceBridgeEnabled = false,
                        calendarEnabled = true,
                        calendarHandler = { _, _, _ ->
                            switchedAccountOk = false
                            LocalCalendarResponse(200, JSONObject().put("updated", true), committed = true)
                        },
                        calendarSubject = { subject },
                        inForegroundProvider = { true },
                        sendCommittedCalendar = { switchedCommitOutputs.trySend(it) },
                        accountCurrent = { switchedAccountOk },
                    )
                try {
                    val switchFrame =
                        JSONObject(frame.toString())
                            .put("id", "srq-once-switched-acct")
                            .apply {
                                getJSONObject("params")
                                    .getJSONObject("payload")
                                    .put("call_id", "call-switch-acct")
                                    .put("idempotency_key", "idem-switch-acct")
                            }
                    switchedBridge.receivePluginRequest(switchFrame)
                    val switchErr = withTimeout(4000) { switchedOutputs.receive() }
                    assertEquals(4403, switchErr.getJSONObject("error").getInt("code"))
                    assertTrue(switchedCommitOutputs.tryReceive().isFailure)
                } finally {
                    switchedBridge.close()
                }
            } finally {
                sub.close()
                bridge.close()
            }
        }

    @Test
    fun onceReadDeliversReplyAfterSelfConsumptionCloseAndBlocksAccountOrSessionSwitch() =
        runBlocking {
            val nowMs = 1_767_000_000_000L
            val subject = MobileGrantSubject("https://phone.local", "acct-once-read", "cal-once-read-dev", "rose")
            val cal = MobileCalendarInfo("1", 1L, "个人", "", "LOCAL", writable = true, primary = false)
            val tmrEvent =
                MobileCalendarEventRecord(
                    id = "e-tmr",
                    calendarId = "1",
                    title = "明天十点周会",
                    start = Instant.parse("2026-12-30T02:00:00Z"),
                    end = Instant.parse("2026-12-30T03:00:00Z"),
                    timezone = "Asia/Shanghai",
                )
            var revokeBeforeConsume: (() -> Unit)? = null
            val backend =
                object : CalendarProviderBackend {
                    override fun hasReadPermission() = true

                    override fun hasWritePermission() = true

                    override fun listCalendars(includeReadOnly: Boolean) = listOf(cal)

                    override fun queryEvents(
                        calendarIds: Set<String>,
                        start: Instant,
                        end: Instant,
                        zone: ZoneId,
                    ): List<MobileCalendarEventRecord> {
                        revokeBeforeConsume?.invoke()
                        return listOf(tmrEvent)
                    }

                    override fun getEventById(eventId: String) = tmrEvent.takeIf { it.id == eventId }

                    override fun createEvent(input: MobileCalendarCreateInput) = throw UnsupportedOperationException()

                    override fun updateEvent(input: MobileCalendarUpdateInput) = throw UnsupportedOperationException()

                    override fun deleteEvent(eventId: String) = false
                }

            fun listFrame(id: String): JSONObject =
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", "plugin.request")
                    .put(
                        "params",
                        JSONObject()
                            .put("session_id", "c")
                            .put("plugin", LocalCalendarBridgeProtocol.PLUGIN_ID)
                            .put("name", LocalCalendarBridgeProtocol.CLIENT_REQUEST_NAME)
                            .put(
                                "payload",
                                JSONObject()
                                    .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                                    .put("call_id", "call-$id")
                                    .put("idempotency_key", "idem-$id")
                                    .put(
                                        "request",
                                        JSONObject()
                                            .put("action", "list")
                                            .put("start", "2026-12-30T00:00:00+08:00")
                                            .put("end", "2026-12-31T00:00:00+08:00"),
                                    ),
                            ),
                    )

            // 1. ONCE read ("我明天有什么安排"): self-consumption closes bridge synchronously, Turn 1 still delivers
            // real events with committed=false & onceConsumedBySelf=true, and Turn 2 returns authorization_revoked.
            val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
            store.upsert(
                MobileCapabilityGrant(
                    grantId = "once-read-1",
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(calendarIds = setOf("1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.ONCE,
                    createdAtWallMs = nowMs - 1_000L,
                ),
            )
            val handler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = store,
                    policyEngine = MobileGrantPolicyEngine(store),
                    ledger = InMemoryLocalCalendarIdempotencyLedger(),
                    wallClock = { nowMs },
                    zoneProvider = { ZoneId.of("Asia/Shanghai") },
                )
            var lastResponse: LocalCalendarResponse? = null
            val roster = PhoneProfileGrants().apply { retain(listOf("rose")) }
            val period = roster.capture("rose")
            val normalOutputs = Channel<JSONObject>(8)
            val committedSinkOutputs = Channel<JSONObject>(8)
            var activeAccess = true
            var accountActive = true
            val bridge =
                PhoneBridge(
                    device = "cal-once-read-dev",
                    profile = "rose",
                    protocol = PhoneProtocol(false, false, false, allowlist = false),
                    parent = this,
                    phoneLock =
                        object : PhoneLock {
                            override fun unlocked() = true

                            override fun observe(onLock: () -> Unit) = AutoCloseable {}
                        },
                    profileAccess = period,
                    current = {
                        resolveActiveCalendarSubject(
                            subject.accountIdentity,
                            subject.botProfile,
                            subject.normalizedOrigin,
                            store,
                            nowMs,
                            localCalendarHandlerEnabled = true,
                            preferredDeviceId = subject.deviceId,
                        ) != null
                    },
                    scope = { if (it == "c") PhoneCallScope(it, "epoch", NativeAdmission("A", 1)) else null },
                    canWrite = false,
                    approve = { _, _ -> true },
                    onPhone = { _, _, _ -> {} },
                    clock = { nowMs },
                    create = { _, _, _ -> throw AssertionError("no shell exec") },
                    send = { frame ->
                        if (activeAccess && period.current) normalOutputs.trySend(frame)
                    },
                    deviceBridgeEnabled = false,
                    calendarEnabled = true,
                    calendarHandler = { own, req, cancelled ->
                        handler.handleSuspending(own, req, cancelled).also { lastResponse = it }
                    },
                    calendarSubject = {
                        resolveActiveCalendarSubject(
                            subject.accountIdentity,
                            subject.botProfile,
                            subject.normalizedOrigin,
                            store,
                            nowMs,
                            localCalendarHandlerEnabled = true,
                            preferredDeviceId = subject.deviceId,
                        )
                    },
                    inForegroundProvider = { true },
                    sendCommittedCalendar = { frame ->
                        if (accountActive) committedSinkOutputs.trySend(frame)
                    },
                    accountCurrent = { accountActive },
                )
            val sub =
                store.addListener { changed ->
                    if (changed == null || changed.matches(subject)) {
                        activeAccess = false
                        roster.retain(emptyList())
                        bridge.close()
                    }
                }
            try {
                bridge.receivePluginRequest(listFrame("srq-once-read-1"))
                val delivered = withTimeout(4000) { committedSinkOutputs.receive() }
                assertTrue("Normal send must drop after close", normalOutputs.tryReceive().isFailure)
                assertEquals(false, lastResponse?.committed)
                assertEquals(true, lastResponse?.onceConsumedBySelf)
                val firstVal = delivered.getJSONObject("result").getJSONObject("value")
                assertEquals(1, firstVal.getInt("count"))
                assertEquals("e-tmr", firstVal.getJSONArray("events").getJSONObject(0).getString("id"))
                assertTrue(store.activeGrantsFor(subject, nowMs).isEmpty())

                val roster2 = PhoneProfileGrants().apply { retain(listOf("rose")) }
                val afterBridge =
                    PhoneBridge(
                        device = "cal-once-read-dev",
                        profile = "rose",
                        protocol = PhoneProtocol(false, false, false, allowlist = false),
                        parent = this,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                        profileAccess = roster2.capture("rose"),
                        current = { true },
                        scope = { if (it == "c") PhoneCallScope(it, "epoch", NativeAdmission("A", 1)) else null },
                        canWrite = false,
                        approve = { _, _ -> true },
                        onPhone = { _, _, _ -> {} },
                        clock = { nowMs },
                        create = { _, _, _ -> throw AssertionError("no shell exec") },
                        send = { normalOutputs.trySend(it) },
                        deviceBridgeEnabled = false,
                        calendarEnabled = true,
                        calendarHandler = handler::handleSuspending,
                        calendarSubject = {
                            resolveActiveCalendarSubject(
                                subject.accountIdentity,
                                subject.botProfile,
                                subject.normalizedOrigin,
                                store,
                                nowMs,
                                localCalendarHandlerEnabled = true,
                                preferredDeviceId = subject.deviceId,
                            )
                        },
                        inForegroundProvider = { true },
                    )
                try {
                    afterBridge.receivePluginRequest(listFrame("srq-once-read-2"))
                    val secondVal =
                        withTimeout(4000) { normalOutputs.receive() }
                            .getJSONObject("result")
                            .getJSONObject("value")
                    assertEquals("authorization_revoked", secondVal.getString("code"))
                } finally {
                    afterBridge.close()
                }
            } finally {
                sub.close()
                bridge.close()
            }

            // 2. Explicit user revoke BEFORE consumeOnceIfNeeded: onceConsumedBySelf=false, Turn 1 denied.
            val revokeStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
            revokeStore.upsert(
                MobileCapabilityGrant(
                    grantId = "once-read-rev",
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(calendarIds = setOf("1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.ONCE,
                    createdAtWallMs = nowMs - 1_000L,
                ),
            )
            val revokeHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = revokeStore,
                    policyEngine = MobileGrantPolicyEngine(revokeStore),
                    ledger = InMemoryLocalCalendarIdempotencyLedger(),
                    wallClock = { nowMs },
                    zoneProvider = { ZoneId.of("Asia/Shanghai") },
                )
            var revResp: LocalCalendarResponse? = null
            val revOutputs = Channel<JSONObject>(4)
            val revCommittedOutputs = Channel<JSONObject>(4)
            val revRoster = PhoneProfileGrants().apply { retain(listOf("rose")) }
            val revBridge =
                PhoneBridge(
                    device = "cal-once-read-dev",
                    profile = "rose",
                    protocol = PhoneProtocol(false, false, false, allowlist = false),
                    parent = this,
                    phoneLock =
                        object : PhoneLock {
                            override fun unlocked() = true

                            override fun observe(onLock: () -> Unit) = AutoCloseable {}
                        },
                    profileAccess = revRoster.capture("rose"),
                    current = { true },
                    scope = { if (it == "c") PhoneCallScope(it, "epoch", NativeAdmission("A", 1)) else null },
                    canWrite = false,
                    approve = { _, _ -> true },
                    onPhone = { _, _, _ -> {} },
                    clock = { nowMs },
                    create = { _, _, _ -> throw AssertionError("no shell exec") },
                    send = { revOutputs.trySend(it) },
                    deviceBridgeEnabled = false,
                    calendarEnabled = true,
                    calendarHandler = { own, req, cancelled ->
                        revokeHandler.handleSuspending(own, req, cancelled).also { revResp = it }
                    },
                    calendarSubject = { subject },
                    inForegroundProvider = { true },
                    sendCommittedCalendar = { revCommittedOutputs.trySend(it) },
                    accountCurrent = { true },
                )
            revokeBeforeConsume = {
                revokeStore.revokeCapability(subject, MobileCapability.CALENDAR, nowMs)
            }
            try {
                revBridge.receivePluginRequest(listFrame("srq-once-read-pre-rev"))
                val revMsg = withTimeout(4000) { revOutputs.receive() }
                assertTrue(revCommittedOutputs.tryReceive().isFailure)
                assertEquals(false, revResp?.onceConsumedBySelf)
                assertEquals(false, revResp?.committed)
                assertEquals("authorization_revoked", revMsg.getJSONObject("result").getJSONObject("value").getString("code"))
            } finally {
                revokeBeforeConsume = null
                revBridge.close()
            }

            // 3. Account switch or session mismatch after onceConsumedBySelf=true blocks reply delivery (4403).
            val switchCases = listOf("account" to true, "session" to false)
            for ((label, flipAccount) in switchCases) {
                val out = Channel<JSONObject>(4)
                val commitOut = Channel<JSONObject>(4)
                var acctOk = true
                var activeScope: PhoneCallScope? = PhoneCallScope("c", "epoch", NativeAdmission("A", 1))
                val swRoster = PhoneProfileGrants().apply { retain(listOf("rose")) }
                val swBridge =
                    PhoneBridge(
                        device = "cal-once-read-dev",
                        profile = "rose",
                        protocol = PhoneProtocol(false, false, false, allowlist = false),
                        parent = this,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                        profileAccess = swRoster.capture("rose"),
                        current = { true },
                        scope = { if (it == "c") activeScope else null },
                        canWrite = false,
                        approve = { _, _ -> true },
                        onPhone = { _, _, _ -> {} },
                        clock = { nowMs },
                        create = { _, _, _ -> throw AssertionError("no shell exec") },
                        send = { out.trySend(it) },
                        deviceBridgeEnabled = false,
                        calendarEnabled = true,
                        calendarHandler = { _, _, _ ->
                            if (flipAccount) {
                                acctOk = false
                            } else {
                                activeScope = PhoneCallScope("c", "epoch-2", NativeAdmission("B", 2))
                            }
                            LocalCalendarResponse(
                                status = 200,
                                body = JSONObject().put("count", 1),
                                committed = false,
                                onceConsumedBySelf = true,
                            )
                        },
                        calendarSubject = { subject },
                        inForegroundProvider = { true },
                        sendCommittedCalendar = { commitOut.trySend(it) },
                        accountCurrent = { acctOk },
                    )
                try {
                    swBridge.receivePluginRequest(listFrame("srq-once-read-sw-$label"))
                    val errMsg = withTimeout(4000) { out.receive() }
                    assertEquals(4403, errMsg.getJSONObject("error").getInt("code"))
                    assertTrue(commitOut.tryReceive().isFailure)
                } finally {
                    swBridge.close()
                }
            }
        }

    @Test
    fun detachAndCloseForwardCompletedScopeToComputerTurnEndedCallback() =
        runBlocking {
            val events = mutableListOf<Triple<String?, PhoneCallScope?, Long>>()
            val client =
                Client(
                    this,
                    onComputerTurnEnded = { sid, completed, bridgeId -> events += Triple(sid, completed, bridgeId) },
                )
            val completedScope = PhoneCallScope("c", "epoch", client.run)
            try {
                client.link.detach("c", completedScope)
                client.link.detach("c", null, notifyComputerTurnEnded = false)
                client.link.detach("c")
            } finally {
                client.link.close()
            }
            assertEquals(
                listOf(
                    Triple("c", completedScope, client.link.bridgeId),
                    Triple("c", null, client.link.bridgeId),
                    Triple(null, null, client.link.bridgeId),
                ),
                events,
            )

            val suppressedEvents = mutableListOf<Triple<String?, PhoneCallScope?, Long>>()
            val suppressedClient =
                Client(
                    this,
                    onComputerTurnEnded = { sid, completed, bridgeId -> suppressedEvents += Triple(sid, completed, bridgeId) },
                )
            suppressedClient.link.detach("c", null, notifyComputerTurnEnded = false)
            suppressedClient.link.close(notifyTurnEnded = false)
            assertTrue(suppressedEvents.isEmpty())
            assertTrue(suppressedClient.link.bridgeId > client.link.bridgeId)
        }

    @Test
    fun computerUseGrantHas420sTtlSurvives210sAndExpiresWithDiagnostics() =
        runBlocking {
            val execDiagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val client = Client(this, computerEnabled = true, onDiagnostic = { execDiagnostics.add(it) })
            try {
                with(client) {
                    request("authorize", auth("cu-1").put("tool", "computer_use").put("detail", "tap"))
                    val granted = result()
                    assertEquals("once", granted.getString("scope"))
                    assertEquals(420, granted.getInt("expires_in_s"))
                    val token = granted.getString("grant")

                    now = 210_000L
                    request("exec", command(token, "cu-exec-1"))
                    assertEquals("ok", result().getString("output"))
                    assertEquals(1, actions.get())

                    now = 420_000L
                    request("exec", command(token, "cu-exec-2"))
                    assertEquals(4403, error())
                    assertEquals(1, actions.get())
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_INVALID_AT_EXEC in execDiagnostics)
                }
            } finally {
                client.link.close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun computerUseGrantTimerRevokesAt420sWithDiagnostics() =
        runTest {
            val timerDiagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val timedClient =
                Client(
                    this,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    computerEnabled = true,
                    clockOverride = { testScheduler.currentTime },
                    onDiagnostic = { timerDiagnostics.add(it) },
                )
            try {
                with(timedClient) {
                    request("authorize", auth("cu-timer").put("tool", "computer_use").put("detail", "tap"))
                    runCurrent()
                    val granted = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertEquals(420, granted.getInt("expires_in_s"))
                    val token = granted.getString("grant")

                    testScheduler.advanceTimeBy(210_000L)
                    runCurrent()
                    assertTrue(checkNotNull(canContinue).invoke())
                    assertFalse(PhoneBridgeDiagnosticEvent.GRANT_TTL_REVOKED in timerDiagnostics)

                    testScheduler.advanceTimeBy(210_000L)
                    runCurrent()
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_TTL_REVOKED in timerDiagnostics)
                    assertFalse(checkNotNull(canContinue).invoke())

                    request("exec", command(token, "cu-after-timer"))
                    runCurrent()
                    val errCode =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("error")
                            .getInt("code")
                    assertEquals(4403, errCode)
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_NOT_FOUND_OR_MISMATCH in timerDiagnostics)
                }
            } finally {
                timedClient.link.close()
                runCurrent()
            }
        }

    @Test
    fun computerUseGrantStillRevokesImmediatelyOnLockProfileRevokeCancelAndRelease() =
        runBlocking {
            for (reason in listOf("lock", "profile", "cancel", "release")) {
                val diagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
                val client = Client(this, computerEnabled = true, onDiagnostic = { diagnostics.add(it) })
                try {
                    with(client) {
                        request("authorize", auth("cu-$reason").put("tool", "computer_use").put("detail", "tap"))
                        val token = result().getString("grant")
                        when (reason) {
                            "lock" -> checkNotNull(locked).invoke()
                            "profile" -> roster.restrict(listOf("lily"))
                            "cancel" -> {
                                wait = CompletableDeferred()
                                request("exec", command(token, "cu-step"))
                                withTimeout(2000) { began.await() }
                                request("cancel", JSONObject().put("exec_id", "cu-step"))
                                val replies = listOf(response(), response())
                                assertTrue(replies.any { it.optJSONObject("result")?.optBoolean("cancelled") == true })
                                assertTrue(replies.any { it.optJSONObject("error")?.optInt("code") == 4403 })
                            }
                            "release" -> {
                                request("release", JSONObject().put("grant", token))
                                assertTrue(result().getBoolean("released"))
                            }
                        }
                        withTimeout(2000) { closed.await() }
                        assertFalse(checkNotNull(canContinue).invoke())
                        request("exec", command(token, "cu-after"))
                        assertEquals(4403, error())
                        assertTrue(PhoneBridgeDiagnosticEvent.GRANT_NOT_FOUND_OR_MISMATCH in diagnostics)
                        assertFalse(PhoneBridgeDiagnosticEvent.GRANT_TTL_REVOKED in diagnostics)
                    }
                } finally {
                    client.link.close()
                }
            }
        }

    @Test
    fun computerUseEnforcesStartedReplayGuardAndGrantLimitDiagnostics() =
        runBlocking {
            val diagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val client = Client(this, computerEnabled = true, onDiagnostic = { diagnostics.add(it) })
            try {
                with(client) {
                    request("authorize", auth("cu-dup").put("tool", "computer_use").put("detail", "tap"))
                    assertEquals(420, result().getInt("expires_in_s"))

                    request("authorize", auth("cu-dup").put("tool", "computer_use").put("detail", "tap"))
                    assertTrue(result().getBoolean("denied"))
                    assertTrue(PhoneBridgeDiagnosticEvent.CALL_ID_REPLAY in diagnostics)

                    for (index in 2..8) {
                        request("authorize", auth("cu-$index").put("tool", "computer_use").put("detail", "tap"))
                        assertTrue(result().has("grant"))
                    }

                    request("authorize", auth("cu-9").put("tool", "computer_use").put("detail", "tap"))
                    assertTrue(result().getBoolean("denied"))
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_LIMIT_EXCEEDED in diagnostics)
                }
            } finally {
                client.link.close()
            }
        }

    @Test
    fun fileAndTerminalGrantsRetain180sTtl() =
        runBlocking {
            val waitedDiagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val waitedClient = Client(this, onDiagnostic = { waitedDiagnostics.add(it) })
            try {
                with(waitedClient) {
                    decision = CompletableDeferred()
                    request("authorize", auth("read-wait"))
                    withTimeout(2000) { asked.await() }
                    now = 50_500L
                    decision?.complete(true)
                    val readWaited = result()
                    assertEquals(129, readWaited.getInt("expires_in_s"))

                    now = 230_500L
                    request("exec", command(readWaited.getString("grant"), "read-expired"))
                    assertEquals(4403, error())
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_INVALID_AT_EXEC in waitedDiagnostics)
                }
            } finally {
                waitedClient.link.close()
            }

            val diagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val client = Client(this, onDiagnostic = { diagnostics.add(it) })
            try {
                with(client) {
                    request("authorize", auth("read-full"))
                    assertEquals(180, result().getInt("expires_in_s"))

                    now = 1_000L
                    request(
                        "authorize",
                        auth("bash-1").put("tool", "terminal").put("summary", "pwd").put("detail", "pwd"),
                    )
                    val bashGranted = result()
                    assertEquals(180, bashGranted.getInt("expires_in_s"))
                    val bashToken = bashGranted.getString("grant")

                    now = 180_999L
                    request("exec", command(bashToken, "bash-ok"))
                    assertEquals("ok", result().getString("output"))

                    now = 181_000L
                    request("exec", command(bashToken, "bash-expired"))
                    assertEquals(4403, error())
                    assertEquals(1, actions.get())
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_INVALID_AT_EXEC in diagnostics)
                }
            } finally {
                client.link.close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun approvalTimeoutIsDistinguishedFromExplicitDenyAndReplay() =
        runTest {
            val diagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val client =
                Client(
                    this,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clockOverride = { testScheduler.currentTime },
                    onDiagnostic = { diagnostics.add(it) },
                )
            try {
                with(client) {
                    decision = CompletableDeferred()
                    request("authorize", auth("wait-timeout"))
                    runCurrent()
                    assertTrue(asked.isCompleted)

                    testScheduler.advanceTimeBy(119_999L)
                    runCurrent()
                    assertTrue(outputs.tryReceive().isFailure)

                    testScheduler.advanceTimeBy(1L)
                    runCurrent()
                    val timedOut = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertTrue(timedOut.getBoolean("denied"))
                    assertEquals("expired", timedOut.getString("code"))
                    assertEquals("Approval timed out before execution", timedOut.getString("reason"))

                    decision = null
                    allow = false
                    request("authorize", auth("explicit-deny"))
                    runCurrent()
                    val explicit = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertTrue(explicit.getBoolean("denied"))
                    assertEquals("not_allowed", explicit.getString("code"))
                    assertEquals("Not authorized on this phone", explicit.getString("reason"))

                    request("authorize", auth("explicit-deny"))
                    runCurrent()
                    val replayed = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertTrue(replayed.getBoolean("denied"))
                    assertEquals("invalid_or_unavailable", replayed.getString("code"))
                    assertTrue(PhoneBridgeDiagnosticEvent.CALL_ID_REPLAY in diagnostics)
                }
            } finally {
                client.link.close()
                runCurrent()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun ttlExpiredGrantReportsExpiredOnLateExecWithoutCrossTurnOracle() =
        runTest {
            // Case 1: TTL timer already evicted grant; late exec reads bounded revokedReasons.
            val timerDiagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val timerClient =
                Client(
                    this,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clockOverride = { testScheduler.currentTime },
                    onDiagnostic = { timerDiagnostics.add(it) },
                )
            try {
                with(timerClient) {
                    request("authorize", auth("ttl-timer-read"))
                    runCurrent()
                    val token =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")

                    testScheduler.advanceTimeBy(180_000L)
                    runCurrent()
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_TTL_REVOKED in timerDiagnostics)

                    request("exec", command(token, "late-after-timer"))
                    runCurrent()
                    val err = outputs.tryReceive().getOrThrow().getJSONObject("error")
                    assertEquals(4403, err.getInt("code"))
                    assertEquals("Phone approval expired before execution", err.getString("message"))
                    assertEquals("expired", err.getJSONObject("data").getString("code"))
                    assertEquals("Phone approval expired before execution", err.getJSONObject("data").getString("reason"))
                    assertEquals(0, actions.get())

                    // A different turn probing the same expired grant key does not learn expiry status.
                    run = NativeAdmission("B", 2)
                    request("exec", command(token, "other-turn-probe"))
                    runCurrent()
                    val probeErr = outputs.tryReceive().getOrThrow().getJSONObject("error")
                    assertEquals(4403, probeErr.getInt("code"))
                    assertEquals("invalid_or_unavailable", probeErr.getJSONObject("data").getString("code"))
                }
            } finally {
                timerClient.link.close()
                runCurrent()
            }
        }

    @Test
    fun ttlExpiredGrantReportsExpiredOnLateExecBeforeTimerRuns() =
        runBlocking {
            val execDiagnostics = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val clockClient = Client(this, onDiagnostic = { execDiagnostics.add(it) })
            try {
                with(clockClient) {
                    val token = grant()
                    now = 180_000L
                    request("exec", command(token, "late-before-timer"))
                    val firstErr = response().getJSONObject("error")
                    assertEquals(4403, firstErr.getInt("code"))
                    assertEquals("Phone approval expired before execution", firstErr.getString("message"))
                    assertEquals("expired", firstErr.getJSONObject("data").getString("code"))
                    assertTrue(PhoneBridgeDiagnosticEvent.GRANT_INVALID_AT_EXEC in execDiagnostics)

                    request("exec", command(token, "late-repeat"))
                    val secondErr = response().getJSONObject("error")
                    assertEquals(4403, secondErr.getInt("code"))
                    assertEquals("Phone approval expired before execution", secondErr.getString("message"))
                    assertEquals("expired", secondErr.getJSONObject("data").getString("code"))
                    assertEquals(0, actions.get())
                }
            } finally {
                clockClient.link.close()
            }
        }

    @Test
    fun postEnteredExecCancellationLockAndInvalidationEmitOutcomeUnknownDistinctFromPreExecRefusal() =
        runBlocking {
            // 1. Cancel after enteredExec.
            val cancelDiag = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val cancelClient = Client(this, onDiagnostic = { cancelDiag.add(it) })
            try {
                with(cancelClient) {
                    val token = grant()
                    wait = CompletableDeferred()
                    request("exec", command(token, "cancel-mid"))
                    withTimeout(2000) { began.await() }
                    request("cancel", JSONObject().put("exec_id", "cancel-mid"))
                    val replies = listOf(response(), response())
                    val err = replies.single { it.has("error") }.getJSONObject("error")
                    assertEquals(4403, err.getInt("code"))
                    assertEquals("outcome_unknown", err.getJSONObject("data").getString("code"))
                    assertTrue(err.getString("message").contains("outcome_unknown"))
                    assertTrue(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN in cancelDiag)
                    assertEquals(1, actions.get())
                }
            } finally {
                cancelClient.link.close()
            }

            // 2. Lock after enteredExec while provider is blocked.
            val lockDiag = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val lockClient = Client(this, onDiagnostic = { lockDiag.add(it) })
            try {
                with(lockClient) {
                    val token = grant()
                    wait = CompletableDeferred()
                    request("exec", command(token, "lock-mid").put("command", "blocked"))
                    withTimeout(2000) { began.await() }
                    checkNotNull(locked).invoke()
                    wait?.complete(Unit)
                    val err = response().getJSONObject("error")
                    assertEquals(4403, err.getInt("code"))
                    assertEquals("outcome_unknown", err.getJSONObject("data").getString("code"))
                    assertTrue(err.getString("message").contains("outcome_unknown"))
                    assertTrue(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN in lockDiag)
                    assertEquals(1, actions.get())
                }
            } finally {
                lockClient.link.close()
            }

            // 3. Post-exec turn invalidation during reply check.
            val invDiag = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val invClient = Client(this, onDiagnostic = { invDiag.add(it) })
            try {
                with(invClient) {
                    val token = grant()
                    onCurrent = { if (receipts.get() > 0) run = NativeAdmission("replacement", 2) }
                    request("exec", command(token, "inv-post"))
                    val err = response().getJSONObject("error")
                    assertEquals(4403, err.getInt("code"))
                    assertEquals("outcome_unknown", err.getJSONObject("data").getString("code"))
                    assertTrue(err.getString("message").contains("outcome_unknown"))
                    assertTrue(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN in invDiag)
                    assertEquals(1, actions.get())
                }
            } finally {
                invClient.link.close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preExecWithdrawalDoesNotEmitOutcomeUnknownAndSerialComputerUseApprovalsHonorVirtualClock() =
        runTest {
            // Pre-exec refusal emits invalid_or_unavailable without OUTCOME_UNKNOWN.
            val preDiag = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val preClient =
                Client(
                    this,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clockOverride = { testScheduler.currentTime },
                    onDiagnostic = { preDiag.add(it) },
                )
            try {
                with(preClient) {
                    request("authorize", auth("pre-exec"))
                    runCurrent()
                    val token =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("grant")
                    request("exec", command(token, "queued-step"), "srq-pre-queued")
                    link.detach("c")
                    runCurrent()
                    val err = outputs.tryReceive().getOrThrow().getJSONObject("error")
                    assertEquals(4403, err.getInt("code"))
                    assertEquals("invalid_or_unavailable", err.getJSONObject("data").getString("code"))
                    assertFalse(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN in preDiag)
                    assertEquals(0, actions.get())
                }
            } finally {
                preClient.link.close()
                runCurrent()
            }

            // Serial computer_use approvals (focus_app + bring_to_front) across 208s + 420s boundaries.
            val serialDiag = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
            val serialClient =
                Client(
                    this,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    computerEnabled = true,
                    clockOverride = { testScheduler.currentTime },
                    onDiagnostic = { serialDiag.add(it) },
                )
            try {
                with(serialClient) {
                    request(
                        "authorize",
                        auth("cu-focus-1")
                            .put("tool", "computer_use")
                            .put("detail", """{"action":"focus_app","app":"Chrome","raise_window":true}"""),
                    )
                    runCurrent()
                    val focusRes = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertEquals(420, focusRes.getInt("expires_in_s"))
                    val focusToken = focusRes.getString("grant")

                    testScheduler.advanceTimeBy(208_000L)
                    runCurrent()
                    request("exec", command(focusToken, "cu-focus-exec"))
                    runCurrent()
                    val focusOut =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("output")
                    assertEquals("ok", focusOut)

                    request(
                        "authorize",
                        auth("cu-front-1")
                            .put("tool", "computer_use")
                            .put("detail", """{"action":"bring_to_front","app":"Chrome"}"""),
                    )
                    runCurrent()
                    val frontRes = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertEquals(420, frontRes.getInt("expires_in_s"))
                    val frontToken = frontRes.getString("grant")

                    // Replay of either call_id is refused as invalid_or_unavailable.
                    request("authorize", auth("cu-focus-1").put("tool", "computer_use").put("detail", "replay"))
                    runCurrent()
                    val focusReplay = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertEquals("invalid_or_unavailable", focusReplay.getString("code"))
                    request("authorize", auth("cu-front-1").put("tool", "computer_use").put("detail", "replay"))
                    runCurrent()
                    val frontReplay = outputs.tryReceive().getOrThrow().getJSONObject("result")
                    assertEquals("invalid_or_unavailable", frontReplay.getString("code"))
                    assertTrue(PhoneBridgeDiagnosticEvent.CALL_ID_REPLAY in serialDiag)

                    // 1ms before focus_app 420s boundary focus_app remains valid; at 420s only focus_app expires.
                    testScheduler.advanceTimeBy(211_999L)
                    runCurrent()
                    request("exec", command(focusToken, "cu-focus-edge"))
                    runCurrent()
                    val focusEdgeOut =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("output")
                    assertEquals("ok", focusEdgeOut)

                    testScheduler.advanceTimeBy(1L)
                    runCurrent()
                    request("exec", command(focusToken, "cu-focus-expired"))
                    runCurrent()
                    val focusErr = outputs.tryReceive().getOrThrow().getJSONObject("error")
                    assertEquals(4403, focusErr.getInt("code"))
                    assertEquals("expired", focusErr.getJSONObject("data").getString("code"))
                    assertEquals("Phone approval expired before execution", focusErr.getJSONObject("data").getString("reason"))

                    // bring_to_front issued at t=208s stays valid through t=627,999ms and expires at t=628,000ms.
                    testScheduler.advanceTimeBy(207_999L)
                    runCurrent()
                    request("exec", command(frontToken, "cu-front-edge"))
                    runCurrent()
                    val frontEdgeOut =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                            .getString("output")
                    assertEquals("ok", frontEdgeOut)

                    testScheduler.advanceTimeBy(1L)
                    runCurrent()
                    request("exec", command(frontToken, "cu-front-expired"))
                    runCurrent()
                    val frontErr = outputs.tryReceive().getOrThrow().getJSONObject("error")
                    assertEquals(4403, frontErr.getInt("code"))
                    assertEquals("expired", frontErr.getJSONObject("data").getString("code"))
                    assertEquals(3, actions.get())
                }
            } finally {
                serialClient.link.close()
                runCurrent()
            }

            // Immediate revocation on lock, profile revoke, cancel (mid-exec -> outcome_unknown), and release.
            for (stop in listOf("lock", "profile", "cancel", "release")) {
                val diag = CopyOnWriteArrayList<PhoneBridgeDiagnosticEvent>()
                val c =
                    Client(
                        this,
                        dispatcher = StandardTestDispatcher(testScheduler),
                        computerEnabled = true,
                        clockOverride = { testScheduler.currentTime },
                        onDiagnostic = { diag.add(it) },
                    )
                try {
                    with(c) {
                        val detail =
                            if (stop == "cancel" || stop == "release") {
                                """{"action":"bring_to_front","app":"Chrome"}"""
                            } else {
                                """{"action":"focus_app","app":"Chrome","raise_window":true}"""
                            }
                        request("authorize", auth("cu-stop-$stop").put("tool", "computer_use").put("detail", detail))
                        runCurrent()
                        val token =
                            outputs
                                .tryReceive()
                                .getOrThrow()
                                .getJSONObject("result")
                                .getString("grant")
                        when (stop) {
                            "lock" -> checkNotNull(locked).invoke()
                            "profile" -> roster.restrict(listOf("lily"))
                            "cancel" -> {
                                wait = CompletableDeferred()
                                request("exec", command(token, "cu-stop-step"))
                                runCurrent()
                                assertTrue(began.isCompleted)
                                request("cancel", JSONObject().put("exec_id", "cu-stop-step"))
                                runCurrent()
                                val replies =
                                    listOf(
                                        outputs.tryReceive().getOrThrow(),
                                        outputs.tryReceive().getOrThrow(),
                                    )
                                val err = replies.single { it.has("error") }.getJSONObject("error")
                                assertEquals(4403, err.getInt("code"))
                                assertEquals("outcome_unknown", err.getJSONObject("data").getString("code"))
                                assertTrue(PhoneBridgeDiagnosticEvent.OUTCOME_UNKNOWN in diag)
                            }
                            "release" -> {
                                request("release", JSONObject().put("grant", token))
                                runCurrent()
                                val released =
                                    outputs
                                        .tryReceive()
                                        .getOrThrow()
                                        .getJSONObject("result")
                                        .getBoolean("released")
                                assertTrue(released)
                            }
                        }
                        runCurrent()
                        assertFalse(checkNotNull(canContinue).invoke())
                        request("exec", command(token, "cu-stop-after"))
                        runCurrent()
                        val afterErr = outputs.tryReceive().getOrThrow().getJSONObject("error")
                        assertEquals(4403, afterErr.getInt("code"))
                        assertEquals("invalid_or_unavailable", afterErr.getJSONObject("data").getString("code"))
                        assertFalse(PhoneBridgeDiagnosticEvent.GRANT_TTL_REVOKED in diag)
                    }
                } finally {
                    c.link.close()
                    runCurrent()
                }
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun authorizeLeasePathSeparatesTimeoutNullExplicitDenyUnavailableInvalidAndTtlExpiry() =
        runTest {
            val cases =
                listOf(
                    "internal-timeout" to
                        PhoneFileExecutionLease(
                            allowed = false,
                            autonomous = false,
                            requestId = "lease-timeout",
                            handle = null,
                            coordinator = null,
                            denialCode = PHONE_OUTCOME_EXPIRED_CODE,
                            denialReason = PHONE_OUTCOME_APPROVAL_TIMEOUT_REASON,
                        ),
                    "null-lease" to null,
                    "explicit-deny" to
                        PhoneFileExecutionLease(
                            allowed = false,
                            autonomous = false,
                            requestId = "lease-deny",
                            handle = null,
                            coordinator = null,
                            denialCode = PHONE_OUTCOME_EXPLICIT_DENIED_CODE,
                            denialReason = PHONE_OUTCOME_EXPLICIT_DENIED_REASON,
                        ),
                    "queue-full-or-dismiss" to
                        PhoneFileExecutionLease(
                            allowed = false,
                            autonomous = false,
                            requestId = "lease-unavailable",
                            handle = null,
                            coordinator = null,
                            denialCode = PHONE_OUTCOME_INVALID_CODE,
                            denialReason = PHONE_OUTCOME_INVALID_REASON,
                        ),
                )
            for ((label, leaseResult) in cases) {
                val client =
                    Client(
                        this,
                        dispatcher = StandardTestDispatcher(testScheduler),
                        clockOverride = { testScheduler.currentTime },
                        authorizeLeaseOverride = { _, _, _, _, _ -> leaseResult },
                    )
                try {
                    with(client) {
                        request("authorize", auth("lease-$label"))
                        runCurrent()
                        val res =
                            outputs
                                .tryReceive()
                                .getOrThrow()
                                .getJSONObject("result")
                        assertTrue(res.getBoolean("denied"))
                        when (label) {
                            "internal-timeout" -> {
                                assertEquals(PHONE_OUTCOME_EXPIRED_CODE, res.getString("code"))
                                assertEquals(PHONE_OUTCOME_APPROVAL_TIMEOUT_REASON, res.getString("reason"))
                            }
                            "explicit-deny" -> {
                                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, res.getString("code"))
                                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, res.getString("reason"))
                            }
                            "null-lease", "queue-full-or-dismiss" -> {
                                assertEquals(PHONE_OUTCOME_INVALID_CODE, res.getString("code"))
                                assertEquals(PHONE_OUTCOME_INVALID_REASON, res.getString("reason"))
                            }
                        }
                    }
                } finally {
                    client.link.close()
                    runCurrent()
                }
            }

            // Post-approval invalidation (handle revoked) and post-approval TTL expiry stay distinct.
            var postClockMs = 0L
            val subject = MobileGrantSubject("https://phone.local", "acct-lease", "id-phone", "rose")
            val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { 1_767_000_000_000L })
            val coordinator = MobileExecutionCoordinator(store, clockWallMs = { 1_767_000_000_000L })
            val root = "content://demo/folder"
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(root)),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = 1_767_000_000_000L,
                ),
            )
            val policyCtx =
                PhoneFilePolicyContext(
                    subject = subject,
                    policyEngine = MobileGrantPolicyEngine(store, coordinator),
                    coordinator = coordinator,
                    nowWallMs = { 1_767_000_000_000L },
                )
            val postInvalidClient =
                Client(
                    this,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clockOverride = { postClockMs },
                    authorizeLeaseOverride = { _, reqId, fileReq, _, _ ->
                        val decision =
                            evaluatePhoneFileAccess(root, folderEditable = false, fileReq, policyCtx, reqId)
                                as PhoneFileAccessDecision.AllowAutonomous
                        coordinator.revokeCapability(subject, MobileCapability.FILES, 1_767_000_000_010L)
                        PhoneFileExecutionLease(
                            allowed = true,
                            autonomous = true,
                            requestId = reqId,
                            handle = decision.handle,
                            coordinator = coordinator,
                            nowWallMs = { 1_767_000_000_010L },
                        )
                    },
                )
            try {
                with(postInvalidClient) {
                    request("authorize", auth("lease-post-invalid").put("detail", "a.txt"))
                    runCurrent()
                    val res =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                    assertTrue(res.getBoolean("denied"))
                    assertEquals(PHONE_OUTCOME_INVALID_CODE, res.getString("code"))
                    assertEquals(PHONE_OUTCOME_INVALID_REASON, res.getString("reason"))
                }
            } finally {
                postInvalidClient.link.close()
                runCurrent()
            }

            val postExpiredClient =
                Client(
                    this,
                    dispatcher = StandardTestDispatcher(testScheduler),
                    clockOverride = { postClockMs },
                    authorizeLeaseOverride = { _, reqId, _, deadline, _ ->
                        postClockMs = deadline
                        PhoneFileExecutionLease(
                            allowed = true,
                            autonomous = false,
                            requestId = reqId,
                            handle = null,
                            coordinator = null,
                        )
                    },
                )
            try {
                with(postExpiredClient) {
                    request("authorize", auth("lease-post-expired"))
                    runCurrent()
                    val res =
                        outputs
                            .tryReceive()
                            .getOrThrow()
                            .getJSONObject("result")
                    assertTrue(res.getBoolean("denied"))
                    assertEquals(PHONE_OUTCOME_EXPIRED_CODE, res.getString("code"))
                    assertEquals(PHONE_OUTCOME_GRANT_EXPIRED_REASON, res.getString("reason"))
                }
            } finally {
                postExpiredClient.link.close()
                runCurrent()
            }
        }

    @Test
    fun executeMultiRootAcquisitionPropagatesChildDenialOutcome() =
        runBlocking {
            val activeLeases = java.util.concurrent.ConcurrentHashMap<String, PhoneFileExecutionLease>()
            val roots = listOf("content://demo/a" to false, "content://demo/b" to false)
            for ((code, reason) in listOf(
                PHONE_OUTCOME_EXPLICIT_DENIED_CODE to PHONE_OUTCOME_EXPLICIT_DENIED_REASON,
                PHONE_OUTCOME_EXPIRED_CODE to PHONE_OUTCOME_APPROVAL_TIMEOUT_REASON,
            )) {
                val result =
                    executeMultiRootAcquisition(
                        roots = roots,
                        requestId = "multi-$code",
                        activeLeases = activeLeases,
                        onRevoked = {},
                        acquireOne = { idx, _, _, childId, _ ->
                            if (idx == 0) {
                                PhoneFileExecutionLease(
                                    allowed = true,
                                    autonomous = false,
                                    requestId = childId,
                                    handle = null,
                                    coordinator = null,
                                    onFinish = { activeLeases.remove(childId) },
                                ).also { activeLeases[childId] = it }
                            } else {
                                PhoneFileExecutionLease(
                                    allowed = false,
                                    autonomous = false,
                                    requestId = childId,
                                    handle = null,
                                    coordinator = null,
                                    denialCode = code,
                                    denialReason = reason,
                                )
                            }
                        },
                        deniedFallback = {
                            PhoneFileExecutionLease(
                                allowed = false,
                                autonomous = false,
                                requestId = "multi-$code",
                                handle = null,
                                coordinator = null,
                                denialCode = PHONE_OUTCOME_INVALID_CODE,
                                denialReason = PHONE_OUTCOME_INVALID_REASON,
                            )
                        },
                    )
                assertFalse(result.allowed)
                assertEquals(code, result.denialCode)
                assertEquals(reason, result.denialReason)
                assertTrue(activeLeases.isEmpty())
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun authorizePreservesInvalidArgsVsExplicitDeniedForComputerUse() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val grants = PhoneProfileGrants().apply { retain(listOf("rose")) }
            val issuer =
                PhoneComputerAccess("acct", "rose", "id-phone", grants.capture("rose")) { _, _, _, _ ->
                    JSONObject().put("ok", true)
                }
            val rejected =
                Client(
                    this,
                    dispatcher = dispatcher,
                    computerOverride = { scope, detail, valid -> issuer.executionResult(scope, detail, valid) },
                )
            try {
                // Unregistered access must stay not_allowed even for invalid args.
                rejected.request(
                    "authorize",
                    JSONObject()
                        .put("session", "c")
                        .put("tool", "computer_use")
                        .put("tool_call_id", "cu-unreg-1")
                        .put("summary", "scroll")
                        .put("detail", """{"action":"scroll","direction":"up","amount":15}"""),
                )
                runCurrent()
                val unregRes =
                    rejected.outputs
                        .tryReceive()
                        .getOrThrow()
                        .getJSONObject("result")
                assertTrue(unregRes.getBoolean("denied"))
                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, unregRes.getString("code"))
                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, unregRes.getString("reason"))

                // Registered + authorized invalid args & unsupported action return invalid_or_unavailable.
                issuer.register()
                rejected.request(
                    "authorize",
                    JSONObject()
                        .put("session", "c")
                        .put("tool", "computer_use")
                        .put("tool_call_id", "cu-invalid-1")
                        .put("summary", "scroll")
                        .put("detail", """{"action":"scroll","direction":"up","amount":15}"""),
                )
                runCurrent()
                val invalidFrame = rejected.outputs.tryReceive().getOrThrow()
                assertFalse(invalidFrame.has("result"))
                val invalidErr = invalidFrame.getJSONObject("error")
                assertEquals(4403, invalidErr.getInt("code"))
                assertEquals("Invalid scroll amount: must be an integer between 1 and 10.", invalidErr.getString("message"))
                assertEquals(PHONE_OUTCOME_INVALID_CODE, invalidErr.getJSONObject("data").getString("code"))
                assertEquals(
                    "Invalid scroll amount: must be an integer between 1 and 10.",
                    invalidErr.getJSONObject("data").getString("reason"),
                )

                rejected.request(
                    "authorize",
                    JSONObject()
                        .put("session", "c")
                        .put("tool", "computer_use")
                        .put("tool_call_id", "cu-resume-1")
                        .put("summary", "resume")
                        .put("detail", """{"action":"resume"}"""),
                )
                runCurrent()
                val resumeFrame = rejected.outputs.tryReceive().getOrThrow()
                assertFalse(resumeFrame.has("result"))
                val resumeErr = resumeFrame.getJSONObject("error")
                assertEquals(4403, resumeErr.getInt("code"))
                assertEquals("Unsupported computer_use action on this phone: resume.", resumeErr.getString("message"))
                assertEquals(PHONE_OUTCOME_INVALID_CODE, resumeErr.getJSONObject("data").getString("code"))
                assertEquals(
                    "Unsupported computer_use action on this phone: resume.",
                    resumeErr.getJSONObject("data").getString("reason"),
                )

                // Revoked access must stay not_allowed even for unsupported action.
                grants.reset()
                rejected.request(
                    "authorize",
                    JSONObject()
                        .put("session", "c")
                        .put("tool", "computer_use")
                        .put("tool_call_id", "cu-revoked-1")
                        .put("summary", "resume")
                        .put("detail", """{"action":"resume"}"""),
                )
                runCurrent()
                val revokedRes =
                    rejected.outputs
                        .tryReceive()
                        .getOrThrow()
                        .getJSONObject("result")
                assertTrue(revokedRes.getBoolean("denied"))
                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, revokedRes.getString("code"))
                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, revokedRes.getString("reason"))
            } finally {
                issuer.close()
                rejected.link.close()
                runCurrent()
            }

            val denied = Client(this, dispatcher = dispatcher, computerEnabled = false)
            try {
                denied.request(
                    "authorize",
                    JSONObject()
                        .put("session", "c")
                        .put("tool", "computer_use")
                        .put("tool_call_id", "cu-denied-1")
                        .put("summary", "scroll")
                        .put("detail", """{"action":"scroll","direction":"up","amount":15}"""),
                )
                runCurrent()
                val deniedRes =
                    denied.outputs
                        .tryReceive()
                        .getOrThrow()
                        .getJSONObject("result")
                assertTrue(deniedRes.getBoolean("denied"))
                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, deniedRes.getString("code"))
                assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, deniedRes.getString("reason"))
            } finally {
                denied.link.close()
                runCurrent()
            }
        }

    @Test
    fun activeSaveLeaseHolderDrainsAtomicallyUnderConcurrentFinishAndDispose() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(100) { round ->
                val completions = CopyOnWriteArrayList<Triple<String, Boolean, String?>>()
                val holder =
                    PhoneSaveLeaseHolder { requestId, succeeded, _, error ->
                        completions.add(Triple(requestId, succeeded, error))
                    }
                val first =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = false,
                        requestId = "save-first-$round",
                        handle = null,
                        coordinator = null,
                    )
                val second =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = false,
                        requestId = "save-second-$round",
                        handle = null,
                        coordinator = null,
                    )
                assertTrue(holder.install(first))
                assertTrue(holder.install(second))
                assertEquals(1, completions.size)
                assertEquals("save-first-$round", completions.single().first)
                assertFalse(completions.single().second)
                assertEquals("文件保存被新操作替代", completions.single().third)

                val barrier = CyclicBarrier(2)
                val finished =
                    pool.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        holder.finishExecution(succeeded = true, failureMessage = null)
                    }
                val disposed =
                    pool.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        holder.dispose()
                    }
                finished.get(5, TimeUnit.SECONDS)
                disposed.get(5, TimeUnit.SECONDS)

                assertEquals(2, completions.size)
                val secondCompletion = completions.last()
                assertEquals("save-second-$round", secondCompletion.first)
                assertFalse(holder.isStillValid())
                holder.dispose()
                assertEquals(2, completions.size)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun activeSaveLeaseHolderDisposeThenInstallDrainsImmediatelyAndReturnsFalse() {
        val completions = CopyOnWriteArrayList<Triple<String, Boolean, String?>>()
        val holder =
            PhoneSaveLeaseHolder { requestId, succeeded, _, error ->
                completions.add(Triple(requestId, succeeded, error))
            }
        val late =
            PhoneFileExecutionLease(
                allowed = true,
                autonomous = false,
                requestId = "save-late",
                handle = null,
                coordinator = null,
            )

        holder.dispose()
        assertFalse(holder.isStillValid())
        assertFalse(holder.install(late))
        assertEquals(1, completions.size)
        assertEquals(Triple("save-late", false, "文件操作已结束或被撤销"), completions.single())
        assertFalse(holder.isStillValid())
        holder.dispose()
        assertEquals(1, completions.size)
    }

    @Test
    fun activeSaveLeaseHolderConcurrentDisposeAndInstallNeverLeaksLease() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(100) { round ->
                val completions = CopyOnWriteArrayList<Triple<String, Boolean, String?>>()
                val holder =
                    PhoneSaveLeaseHolder { requestId, succeeded, _, error ->
                        completions.add(Triple(requestId, succeeded, error))
                    }
                val lease =
                    PhoneFileExecutionLease(
                        allowed = true,
                        autonomous = false,
                        requestId = "save-race-$round",
                        handle = null,
                        coordinator = null,
                    )
                val barrier = CyclicBarrier(2)
                val installed =
                    pool.submit<Boolean> {
                        barrier.await(5, TimeUnit.SECONDS)
                        holder.install(lease)
                    }
                val disposed =
                    pool.submit {
                        barrier.await(5, TimeUnit.SECONDS)
                        holder.dispose()
                    }
                installed.get(5, TimeUnit.SECONDS)
                disposed.get(5, TimeUnit.SECONDS)

                assertFalse(holder.isStillValid())
                assertEquals(1, completions.size)
                assertEquals(Triple("save-race-$round", false, "文件操作已结束或被撤销"), completions.single())
                holder.dispose()
                assertEquals(1, completions.size)
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
