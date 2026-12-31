package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneComputerDeadlineTest {
    private class Driver(
        private val parent: TestScope,
    ) {
        val dispatcher = StandardTestDispatcher(parent.testScheduler)
        val inputs = mutableListOf<String>()
        val started = mutableListOf<String>()
        val replies = mutableMapOf<String, JSONObject>()
        private val profile = PhoneProfileAccess()
        var offsetMs = 0L
        var before: suspend (String) -> Unit = {}
        var after: suspend (String) -> Unit = {}
        private val access =
            PhoneComputerAccess("account", "iris", "phone", profile) { owner, call, valid, _ ->
                val sid = owner.session
                started += sid
                before(sid)
                if (!valid() || !requireNotNull(call.deadline).beginInput()) {
                    return@PhoneComputerAccess computerFailure("not_allowed", "No longer available.")
                }
                inputs += sid
                after(sid)
                JSONObject().put("ok", true)
            }
        val touch = TouchYieldController(onStateChanged = access::onTouchYieldStateChanged)
        private val bridge =
            PhoneBridge(
                device = "phone",
                profile = "iris",
                protocol = PhoneProtocol(true, true, true, true),
                parent = parent,
                phoneLock =
                    object : PhoneLock {
                        override fun unlocked() = true

                        override fun observe(onLock: () -> Unit) = AutoCloseable {}
                    },
                profileAccess = profile,
                current = { true },
                scope = { PhoneCallScope(it, "epoch", NativeAdmission("run-$it", 1)) },
                canWrite = false,
                approve = { _, _ -> error("Unexpected file approval") },
                create = { _, _, _ -> error("Unexpected file command") },
                onPhone = { _, _, _ -> { _ -> } },
                clock = { parent.testScheduler.currentTime + offsetMs },
                send = { check(replies.put(it.getString("id"), it) == null) },
                computer = { owner, detail, valid -> access.executionResult(owner, detail, valid) },
                dispatcher = dispatcher,
            )

        fun open() {
            access.register()
            touch.onSessionStarted()
        }

        fun close() {
            bridge.close()
            access.close()
        }

        private fun send(
            method: String,
            sid: String,
            params: JSONObject,
            id: String = sid,
        ) {
            params.put("session_id", sid).put("device_id", "phone").put("profile", "iris")
            bridge.receive(JSONObject().put("method", "device.$method").put("id", "srq-$method-$id").put("params", params))
        }

        fun issue(
            sid: String,
            seconds: Int = 30,
            dispatch: Boolean = true,
        ) {
            val detail = """{"action":"run_steps","steps":[{"action":"key","keys":"back"},{"action":"key","keys":"back"}]}"""
            send(
                "authorize",
                sid,
                JSONObject()
                    .put("tool", "computer_use")
                    .put("tool_call_id", sid)
                    .put("summary", "Press Back")
                    .put("detail", detail),
            )
            parent.runCurrent()
            val grant = replies.getValue("srq-authorize-$sid").getJSONObject("result")
            assertEquals(420L, grant.getLong("expires_in_s"))
            press(sid, seconds, sid)
            if (dispatch) parent.runCurrent()
        }

        fun press(
            sid: String,
            seconds: Int,
            id: String,
        ) {
            val grant = replies.getValue("srq-authorize-$sid").getJSONObject("result")
            val socket = "/tmp/hcua-0123456789.sock"
            val payload = """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"key":"back"}"""
            val call = "touch $socket.alive; cua-driver call press_key '$payload' --socket $socket"
            val envelope = "source snapshot\neval '" + call.replace("'", "'\\''") + "\n\n__hermes_rc=0'\nexit 0"
            send(
                "exec",
                sid,
                JSONObject()
                    .put("grant", grant.getString("grant"))
                    .put("command", envelope)
                    .put("timeout_s", seconds)
                    .put("exec_id", id),
                id,
            )
        }

        fun cancel(sid: String) {
            send("cancel", sid, JSONObject().put("exec_id", sid))
            parent.runCurrent()
        }

        fun advance(ms: Long) {
            parent.advanceTimeBy(ms)
            parent.runCurrent()
        }

        fun output(sid: String): JSONObject {
            val result = replies.getValue("srq-exec-$sid").getJSONObject("result")
            assertEquals(0, result.getInt("exit_code"))
            return JSONObject(result.getString("output"))
        }
    }

    private fun verify(block: Driver.() -> Unit) =
        runTest {
            val driver = Driver(this)
            Dispatchers.setMain(driver.dispatcher)
            try {
                driver.open()
                driver.block()
            } finally {
                driver.close()
                Dispatchers.resetMain()
            }
        }

    @Test fun pausingDuringValidationDoesNotInventAnUnconfirmedInput() =
        verify {
            before = {
                assertTrue(touch.onOutsideTouch())
                assertTrue(touch.resume())
            }
            issue("validation")
            val stopped = output("validation")
            assertEquals("paused_by_user", stopped.getString("code"))
            assertEquals(0, stopped.getInt("batch_actions_accepted"))
            assertTrue(inputs.isEmpty())
            assertFalse(stopped.has("effect"))
            assertEquals(
                "Phone control was paused and this batch ended. Only the user can resume it on the phone; " +
                    "tools cannot resume it. Android acknowledged 0 actions.",
                stopped.getString("message"),
            )
        }

    @Test fun pausingAfterDeliveryRetainsTheActualAcknowledgement() =
        verify {
            after = {
                assertTrue(touch.onOutsideTouch())
                assertTrue(touch.resume())
            }
            issue("submitted")
            val stopped = output("submitted")
            assertEquals("paused_by_user", stopped.getString("code"))
            assertEquals(1, stopped.getInt("batch_actions_accepted"))
            assertEquals(listOf("submitted"), inputs)
            assertFalse(stopped.has("effect"))
            press("submitted", 30, "latePress")
            advance(0)
            assertEquals("paused_by_user", output("latePress").getString("code"))
            assertEquals(listOf("submitted"), inputs)
        }

    @Test fun eachCommandGetsItsOwnBudgetAndATimedOutBatchCannotRunALateStep() =
        verify {
            before = { delay(20_000) }
            issue("two")
            advance(20_000)
            press("two", 30, "followup")
            advance(20_000)
            assertTrue(output("followup").getBoolean("ok"))
            before = { delay(30_400) }
            issue("expired")
            advance(30_000)
            assertEquals("timeout_before_input", output("expired").getString("code"))
            assertTrue(touch.onOutsideTouch())
            assertTrue(touch.resume())
            before = {}
            press("expired", 30, "late")
            advance(400)
            assertEquals(1, replies.getValue("srq-exec-late").getJSONObject("result").getInt("exit_code"))
            assertEquals(listOf("two", "two"), inputs)
        }

    @Test fun explicitCancellationWhileRunningIsNeverConvertedToATimeoutOrRetried() =
        verify {
            after = { delay(31_000) }
            issue("inflight")
            advance(29_999)
            cancel("inflight")
            advance(1_001)
            assertTrue(replies.getValue("srq-cancel-inflight").getJSONObject("result").getBoolean("cancelled"))
            assertTrue(replies.getValue("srq-exec-inflight").has("error"))
            press("inflight", 30, "repeat")
            advance(0)
            assertTrue(replies.getValue("srq-exec-repeat").has("error"))
            assertEquals(listOf("inflight"), inputs)
        }

    @Test fun queueTimeCountsAgainstTheNativeThirtySecondCommand() =
        verify {
            before = { if (it == "first") delay(30_400) }
            issue("first", seconds = 60)
            issue("queued")
            advance(29_999)
            assertFalse(replies.containsKey("srq-exec-queued"))
            advance(1)
            val error = output("queued")
            assertEquals("timeout_before_input", error.getString("code"))
            assertFalse(error.getBoolean("input_submitted"))
            assertTrue(error.getBoolean("batch_stopped"))
            advance(400)
            assertEquals(listOf("first"), started)
            assertEquals(listOf("first"), inputs)
            assertTrue(output("first").getBoolean("ok"))
        }

    @Test fun expiredBeforeWorkerStartOrDuringSynchronousValidationNeverDispatches() =
        verify {
            issue("worker", dispatch = false)
            offsetMs += 30_000
            advance(0)
            assertTrue(started.isEmpty())
            assertEquals("timeout_before_input", output("worker").getString("code"))
            before = { offsetMs += 30_000 }
            issue("validation")
            assertEquals("timeout_before_input", output("validation").getString("code"))
            assertTrue(inputs.isEmpty())
        }

    @Test fun crossingTheDeadlineDuringOrAfterDeliveryIsAnUnknownOutcome() =
        verify {
            after = { if (it == "blocked") offsetMs += 30_000 else delay(30_400) }
            issue("waiting")
            advance(30_000)
            issue("blocked")
            for (sid in listOf("waiting", "blocked")) {
                val result = output(sid)
                assertFalse(result.getBoolean("ok"))
                assertEquals("timeout_outcome_unknown", result.getString("code"))
                assertTrue(result.getBoolean("input_submitted"))
                assertEquals("unverifiable", result.getString("effect"))
                assertFalse(result.getBoolean("verified"))
            }
            assertEquals(listOf("waiting", "blocked"), inputs)
        }

    @Test fun justInTimeSucceedsAndNativeTimeoutDoesNotExtendTheGrant() =
        verify {
            before = { delay(if (it == "ordinary") 29_999L else 91_000L) }
            issue("ordinary")
            advance(29_999)
            assertTrue(output("ordinary").getBoolean("ok"))
            issue("longer", seconds = 120)
            advance(91_000)
            assertTrue(output("longer").getBoolean("ok"))
            before = { delay(421_000) }
            issue("expired", seconds = 600)
            advance(421_000)
            assertTrue(replies.getValue("srq-exec-expired").has("error"))
            assertEquals(listOf("ordinary", "longer"), inputs)
        }

    @Test fun pauseOrExplicitCancellationReleasesTheQueueBeforeTheHolderFinishes() =
        verify {
            before = { if (it == "first") delay(25_000) }
            issue("first")
            issue("cancelled")
            issue("waiting")
            advance(100)
            cancel("cancelled")
            assertTrue(replies.getValue("srq-cancel-cancelled").getJSONObject("result").getBoolean("cancelled"))
            assertTrue(replies.getValue("srq-exec-cancelled").has("error"))
            assertTrue(touch.onOutsideTouch())
            assertTrue(touch.resume())
            advance(0)
            assertEquals("paused_by_user", output("waiting").getString("code"))
            advance(24_900)
            assertEquals(listOf("first"), started)
            assertTrue(inputs.isEmpty())
            issue("fresh")
            assertEquals(listOf("fresh"), inputs)
        }
}
