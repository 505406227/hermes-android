package app.hermes.android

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
import java.util.concurrent.atomic.AtomicInteger

class PhoneBridgeTest {
    private class Client(
        parent: CoroutineScope,
        val profiles: Boolean = true,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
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
                clock = { now },
                create = { _, _, valid ->
                    canContinue = valid
                    object : PhoneExecution {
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
                },
                send = { outputs.trySend(it) },
                dispatcher = dispatcher,
            )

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

    @Test
    fun aTurnReplacedDuringTheLastProviderCheckCannotReceiveTheReadResult() =
        verify {
            val token = grant()
            onCurrent = { if (receipts.get() > 0) run = NativeAdmission("replacement", 2) }
            request("exec", command(token))
            assertEquals(4403, error())
            assertEquals(1, actions.get())
        }
}
