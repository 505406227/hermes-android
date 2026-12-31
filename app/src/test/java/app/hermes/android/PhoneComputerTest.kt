package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.util.Locale

class PhoneComputerTest {
    private val socket = "/tmp/hcua-0123456789.sock"

    private fun script(
        name: String,
        payload: String,
    ): String {
        val quote = "'\\''"
        val inner = "touch $socket.alive; cua-driver call $name '" + payload.replace("'", "'\"'\"'") + "' --socket $socket"
        return "source snapshot\neval '" + inner.replace("'", quote) + "\n\n__hermes_rc=0'\nexit 0"
    }

    private val get = script("get_window_state", """{"session":"hermes-0123456789ab","window_id":2,"pid":3}""")
    private val click = script("click", """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"element_index":1,"button":"left"}""")

    private suspend fun PhoneExecution.run(command: String) = execute(command, null, null, 20)

    @Test fun acceptsUpstreamTransportButOnlyTheGrantedActionOnce() =
        runBlocking {
            val seen = mutableListOf<String>()
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":1,"capture_after":true}""", { true }) {
                        seen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(call.run(click).getString("output").contains("isError"))
            call.run(click)
            call.run(get)
            call.run(get)
            assertEquals(listOf("click", "get_window_state"), seen)
        }

    @Test fun quotedChineseInputNeverReachesAShellOrChangesTheRequest() =
        runBlocking {
            val text = "It’s John's 茶"
            val detail = JSONObject().put("action", "set_value").put("element", 1).put("value", text)
            var value: String? = null
            val call =
                requireNotNull(
                    phoneComputerExecution(detail.toString(), { true }) {
                        value = it.args.getString("value")
                        JSONObject()
                    },
                )
            val payload = JSONObject().put("session", "hermes-0123456789ab").put("element_index", 1)
            call.run(script("set_value", payload.put("value", "other").toString()))
            assertNull(value)
            call.run(script("set_value", payload.put("value", text).toString()))
            assertEquals(text, value)
        }

    @Test fun captureOnlyNeverActsAndRevokingStopsFurtherReads() =
        runBlocking {
            var active = true
            val modes = mutableListOf<String>()
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"capture","mode":"ax"}""", { active }) {
                        modes += it.mode
                        JSONObject()
                    },
                )
            call.run(click)
            call.run("other")
            call.run(get)
            active = false
            assertTrue(runCatching { call.run(get) }.isFailure)
            assertEquals(listOf("ax"), modes)
            assertNull(phoneComputerExecution("""{"action":"terminal"}""", { true }) { JSONObject() })
            assertNull(phoneComputerExecution("""{"action":"capture","mode":"who"}""", { true }) { JSONObject() })
        }

    @Test fun waitActionIsReadOnlyAndBoundsSeconds() =
        runBlocking {
            var active = true
            var performCalls = 0
            val defaultWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait"}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val zeroWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait","seconds":0}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val maxWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait","seconds":30}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val boundedWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait","seconds":2.5,"capture_after":true}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val listWindows = script("list_windows", """{"session":"hermes-0123456789ab"}""")
            val listApps = script("list_apps", """{"session":"hermes-0123456789ab"}""")
            val getDesktop = script("get_desktop_state", """{"session":"hermes-0123456789ab"}""")
            val bringToFront = script("bring_to_front", """{"session":"hermes-0123456789ab","app":"Chrome"}""")
            val rightClick = script("right_click", """{"session":"hermes-0123456789ab","element_index":1}""")
            val doubleClick = script("double_click", """{"session":"hermes-0123456789ab","element_index":1}""")
            val scroll = script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":1}""")
            val drag = script("drag", """{"session":"hermes-0123456789ab","from_element":1,"to_element":2}""")
            val setValue = script("set_value", """{"session":"hermes-0123456789ab","element_index":1,"value":"x"}""")
            val pressKey = script("press_key", """{"session":"hermes-0123456789ab","key":"enter"}""")
            val typeText = script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}""")
            for (cmd in listOf(
                click,
                listWindows,
                listApps,
                getDesktop,
                bringToFront,
                rightClick,
                doubleClick,
                scroll,
                drag,
                setValue,
                pressKey,
                typeText,
            )) {
                assertTrue("Expected refused for $cmd", defaultWait.run(cmd).getString("output").contains("isError"))
            }
            assertTrue(boundedWait.run(get).getString("output").contains("isError"))
            assertTrue(boundedWait.run(getDesktop).getString("output").contains("isError"))
            assertFalse(
                zeroWait
                    .run(script("start_session", """{"session":"hermes-0123456789ab"}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertFalse(
                maxWait
                    .run(script("end_session", """{"session":"hermes-0123456789ab"}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertEquals(0, performCalls)
            for (bad in listOf(
                """{"action":"wait","app":"Chrome"}""",
                """{"action":"wait","app":null}""",
                """{"action":"wait","app":""}""",
                """{"action":"wait","seconds":-0.0}""",
                """{"action":"wait","seconds":-1}""",
                """{"action":"wait","seconds":31}""",
                """{"action":"wait","seconds":1e400}""",
                """{"action":"wait","seconds":-1e400}""",
                """{"action":"wait","seconds":"NaN"}""",
                """{"action":"wait","seconds":"Infinity"}""",
                """{"action":"wait","seconds":"-Infinity"}""",
                """{"action":"wait","seconds":{}}""",
                """{"action":"wait","seconds":[]}""",
                """{"action":"wait","seconds":null}""",
                """{"action":"wait","seconds":true}""",
                """{"action":"wait","seconds":"2"}""",
                """{"action":"wait","seconds":1234567890123456789012345678901234567890}""",
                """{"action":"wait","seconds":${BigDecimal("30.0000000000000000001")}}""",
            )) {
                assertNull("Expected wait rejected: $bad", phoneComputerExecution(bad, { true }) { JSONObject() })
            }
            active = false
            assertTrue(
                runCatching {
                    defaultWait.run(script("start_session", """{"session":"hermes-0123456789ab"}"""))
                }.exceptionOrNull() is SecurityException,
            )
        }

    @Test fun scrollAcceptsUpstreamDefaultAmountThreeAndCleanStopTeardown() =
        runBlocking {
            val seen = mutableListOf<Long>()
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        seen += it.args.optLong("amount", -1L)
                        JSONObject().put("ok", true)
                    },
                )
            val scrollThree = script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":3}""")
            val scrollTwo = script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":2}""")
            val stopCmd =
                "source snapshot\neval 'cua-driver stop --socket $socket >/dev/null 2>&1; " +
                    "rm -f $socket.alive '\\''$socket.log'\\''\n__hermes_rc=0'\nexit 0"
            assertTrue(call.run(scrollTwo).getString("output").contains("isError"))
            assertFalse(call.run(scrollThree).getString("output").contains("isError"))
            assertFalse(call.run(stopCmd).getString("output").contains("isError"))
            assertEquals(listOf(3L), seen)
            assertNull(phoneComputerExecution("""{"action":"scroll","direction":"down","amount":11}""", { true }) { JSONObject() })
        }

    @Test fun runStepsValidatesBatchOrderRejectsUnsafeArgsAndStopsOnError() =
        runBlocking {
            val seen = mutableListOf<String>()
            val batchFlags = mutableListOf<Boolean>()
            val batchJson =
                """{
                    "action":"run_steps",
                    "capture_after":true,
                    "steps":[
                        {"action":"click","element":1},
                        {"action":"wait","seconds":0.5},
                        {"action":"type","text":"hello"},
                        {"action":"key","keys":"enter"}
                    ]
                }"""
            val call =
                requireNotNull(
                    phoneComputerExecution(batchJson, { true }) {
                        seen += it.name
                        batchFlags += it.batchStep
                        JSONObject().put("ok", true)
                    },
                )
            val click1 = script("click", """{"session":"hermes-0123456789ab","element_index":1,"button":"left"}""")
            val typeHello = script("type_text", """{"session":"hermes-0123456789ab","text":"hello"}""")
            val enter = script("press_key", """{"session":"hermes-0123456789ab","key":"enter"}""")
            assertFalse(call.run(click1).getString("output").contains("isError"))
            // Mid-batch capture must be refused.
            assertTrue(call.run(get).getString("output").contains("isError"))
            assertFalse(call.run(typeHello).getString("output").contains("isError"))
            assertFalse(call.run(enter).getString("output").contains("isError"))
            assertFalse(call.run(get).getString("output").contains("isError"))
            assertEquals(listOf("click", "type_text", "press_key", "get_window_state"), seen)
            assertEquals(listOf(false, true, true, false), batchFlags)

            // Batch stops immediately after first failing step (isError).
            val failingSeen = mutableListOf<String>()
            val failingCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"nope"}]}""",
                        { true },
                    ) {
                        failingSeen += it.name
                        computerFailure("stale_element", "changed")
                    },
                )
            val failType = script("type_text", """{"session":"hermes-0123456789ab","text":"nope"}""")
            assertTrue(failingCall.run(click1).getString("output").contains("isError"))
            assertTrue(failingCall.run(failType).getString("output").contains("isError"))
            assertEquals(listOf("click"), failingSeen)

            // Batch stops on mismatch, ok:false without isError, and thrown exceptions.
            val mismatchSeen = mutableListOf<String>()
            val mismatchCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        mismatchSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            val wrongClick = script("click", """{"session":"hermes-0123456789ab","element_index":2,"button":"left"}""")
            assertTrue(mismatchCall.run(wrongClick).getString("output").contains("isError"))
            assertTrue(mismatchCall.run(click1).getString("output").contains("isError"))
            assertEquals(emptyList<String>(), mismatchSeen)

            val okFalseSeen = mutableListOf<String>()
            val okFalseCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        okFalseSeen += it.name
                        JSONObject().put("ok", false)
                    },
                )
            assertTrue(okFalseCall.run(click1).getString("output").contains("false"))
            val typeHi = script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}""")
            assertTrue(okFalseCall.run(typeHi).getString("output").contains("isError"))
            assertEquals(listOf("click"), okFalseSeen)

            val thrownSeen = mutableListOf<String>()
            val thrownCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        thrownSeen += it.name
                        throw IllegalStateException("boom")
                    },
                )
            var threw = false
            try {
                thrownCall.run(click1)
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertTrue(thrownCall.run(typeHi).getString("output").contains("isError"))
            assertEquals(listOf("click"), thrownSeen)

            // cua-driver stop accepts only exact socket teardown forms.
            val badStopSocket = "source snapshot\neval 'cua-driver stop --socket /tmp/other.sock\n__hermes_rc=0'\nexit 0"
            val badStopTrail =
                "source snapshot\neval 'cua-driver stop --socket $socket >/dev/null 2>&1; " +
                    "rm -f $socket.alive '\\''$socket.log'\\''; echo evil\n__hermes_rc=0'\nexit 0"
            assertTrue(call.run(badStopSocket).getString("output").contains("isError"))
            assertTrue(call.run(badStopTrail).getString("output").contains("isError"))

            // Reject invalid / desktop-only / opaque batch payloads upfront.
            for (bad in listOf(
                """{"action":"program","code":"shot()"}""",
                """{"action":"run_steps","steps":[]}""",
                """{"action":"run_steps","bring_to_front":true,"steps":[{"action":"click","element":1}]}""",
                """{"action":"run_steps","bring_to_front":"true","steps":[{"action":"click","element":1}]}""",
                """{"action":"run_steps","extra":1,"steps":[{"action":"wait","seconds":0.1}]}""",
                """{"action":"run_steps","capture_after":true,"steps":[{"action":"wait","seconds":0.1}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":0.1},{"action":"click","element":1}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":0.1},{"action":"drag","from_element":1,"to_element":2}]}""",
                """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"drag","from_element":1,"to_element":2}]}""",
                """{"action":"run_steps","steps":[{"action":"list_apps"}]}""",
                """{"action":"run_steps","steps":[{"action":"list_windows"}]}""",
                """{"action":"run_steps","steps":[{"action":"focus_app","app":"Chrome"}]}""",
                """{"action":"run_steps","steps":[{"action":"bring_to_front","app":"Chrome"}]}""",
                """{"action":"run_steps","steps":[{"action":"click","element":1,"unknown":1}]}""",
                """{"action":"click","element":1,"button":null}""",
                """{"action":"click","element":1,"button":123}""",
                """{"action":"scroll","direction":null,"amount":1}""",
                """{"action":"scroll","direction":123,"amount":1}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":1.500001}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":-0.0}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":null}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":1.6}]}""",
                """{"action":"run_steps","steps":[{"action":"move","coordinate":[10,10]}]}""",
                """{"action":"run_steps","steps":[{"action":"drag","path":[[1,1],[2,2]]}]}""",
                """{"action":"run_steps","steps":[{"action":"capture"}]}""",
                """{"action":"run_steps","steps":[""" + (1..17).joinToString(",") { """{"action":"wait","seconds":0.1}""" } + """]}""",
            )) {
                assertNull("Expected batch rejected: $bad", phoneComputerExecution(bad, { true }) { JSONObject() })
            }
            assertNotNull(
                phoneComputerExecution("""{"action":"run_steps","steps":[{"action":"wait","seconds":1.5}]}""", { true }) { JSONObject() },
            )
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun resumingAfterTouchCannotTypeOrPressEnterInTheNewlyFocusedEditor() =
        runBlocking {
            val detail =
                """{"action":"run_steps","capture_after":true,"steps":[{"action":"click","element":1},""" +
                    """{"action":"wait","seconds":1},{"action":"type","text":"hello"},{"action":"key","keys":"enter"}]}"""
            val type = script("type_text", """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"text":"hello"}""")
            val enter = script("press_key", """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"key":"enter"}""")
            val scope = PhoneCallScope("session", "epoch", NativeAdmission("run", 1))
            val inputs = mutableListOf<String>()
            var editor = "first"
            val issuer =
                PhoneComputerAccess("account", "iris", "phone", PhoneProfileAccess()) { _, call, valid, _ ->
                    check(valid())
                    inputs += "${call.name}@$editor"
                    JSONObject().put("ok", true)
                }
            val monitor = TouchYieldController(onStateChanged = issuer::onTouchYieldStateChanged)

            fun issue() = requireNotNull(issuer.execution(scope, detail, valid = { true }))

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                issuer.register()
                monitor.onSessionStarted()
                val old = issue()
                old.run(click)
                // The wait is upstream. No driver call observes the intervening pause.
                assertTrue(monitor.onOutsideTouch())
                editor = "second"
                val queuedDuringPause = issue()
                assertTrue(monitor.resume())
                for (command in listOf(type, enter, get)) {
                    val stopped = JSONObject(old.run(command).getString("output"))
                    assertEquals("paused_by_user", stopped.getString("code"))
                    assertEquals("user_touch", stopped.getString("reason"))
                    assertTrue(stopped.getBoolean("batch_stopped"))
                    assertEquals(1, stopped.getInt("batch_actions_accepted"))
                    assertEquals(
                        "Phone control was paused and this batch ended. Only the user can resume it on the phone; " +
                            "tools cannot resume it. Android acknowledged 1 action.",
                        stopped.getString("message"),
                    )
                    assertFalse(stopped.has("effect"))
                }
                val late = JSONObject(queuedDuringPause.run(click).getString("output"))
                assertEquals("paused_by_user", late.getString("code"))
                assertEquals(0, late.getInt("batch_actions_accepted"))
                assertEquals(listOf("click@first"), inputs)
                val next = issue()
                next.run(click)
                next.run(type)
                next.run(enter)
                assertEquals(listOf("click@first", "click@second", "type_text@second", "press_key@second"), inputs)
            } finally {
                issuer.close()
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pauseInvalidatesSuspendedBatchBeforeRapidResumeAndPreservesUnknownInputOutcome() =
        runBlocking {
            val scope = PhoneCallScope("session", "epoch", NativeAdmission("run", 1))
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var inputs = 0
            val issuer =
                PhoneComputerAccess("account", "iris", "phone", PhoneProfileAccess()) { _, _, valid, _ ->
                    inputs++
                    entered.complete(Unit)
                    finish.await()
                    assertFalse(valid())
                    computerFailure("timeout_outcome_unknown", "Input may have reached Android.")
                }
            val monitor = TouchYieldController(onStateChanged = issuer::onTouchYieldStateChanged)
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                issuer.register()
                monitor.onSessionStarted()
                val detail = """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"hi"}]}"""
                val old = requireNotNull(issuer.execution(scope, detail, valid = { true }))
                val first = async { old.run(click) }
                entered.await()
                assertTrue(monitor.pause())
                assertTrue(monitor.resume())
                finish.complete(Unit)
                val stopped = JSONObject(first.await().getString("output"))
                assertEquals("paused_by_user", stopped.getString("code"))
                assertEquals("manual", stopped.getString("reason"))
                assertEquals(0, stopped.getInt("batch_actions_accepted"))
                assertEquals(
                    "Phone control was paused and this batch ended. Only the user can resume it on the phone; " +
                        "tools cannot resume it. Android acknowledged 0 actions. " +
                        "The interrupted input may also have reached Android.",
                    stopped.getString("message"),
                )
                assertEquals("unverifiable", stopped.getString("effect"))
                assertFalse(stopped.getBoolean("verified"))
                assertEquals("timeout_outcome_unknown", stopped.getString("input_code"))
                old.run(script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}"""))
                assertEquals(1, inputs)
            } finally {
                finish.complete(Unit)
                issuer.close()
                Dispatchers.resetMain()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anExpiredActionCannotReleaseItsQueuedCaptureBeforeTheTimeoutIsRecorded() =
        runTest {
            val detail = """{"action":"run_steps","capture_after":true,"steps":[{"action":"click","element":1}]}"""
            val calls = mutableListOf<String>()

            fun issue() =
                requireNotNull(
                    phoneComputerExecution(detail, { true }) { call ->
                        calls += call.name
                        if (call.name == "click") {
                            check(requireNotNull(call.deadline).beginInput())
                            delay(2_000)
                        }
                        JSONObject().put("ok", true)
                    },
                )

            val old = issue()
            val first = async(start = CoroutineStart.UNDISPATCHED) { old.execute(click, null, null, 1) }
            // A lock waiter can run immediately on unlock, before the previous coroutine returns.
            val capture = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { old.run(get) }
            assertFalse(capture.isCompleted)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals("timeout_outcome_unknown", JSONObject(first.await().getString("output")).getString("code"))
            assertEquals(1, capture.await().getInt("exit_code"))
            assertEquals(listOf("click"), calls)

            val fresh = issue()
            assertEquals(0, fresh.run(click).getInt("exit_code"))
            assertEquals(0, fresh.run(get).getInt("exit_code"))
            assertEquals(listOf("click", "click", "get_window_state"), calls)
        }

    @Test
    fun crossingTheDeadlineWhileEncodingTheFirstResultStopsOnlyThatGrant() =
        runTest {
            val detail = """{"action":"run_steps","steps":[{"action":"key","keys":"back"},{"action":"key","keys":"back"}]}"""
            val back = script("press_key", """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"key":"back"}""")
            for (encodedAt in listOf(999L, 1_000L)) {
                val release = CompletableDeferred<Unit>()
                var now = 0L
                var sent = 0
                val request =
                    requireNotNull(
                        phoneComputerExecution(detail, { true }) { call ->
                            check(requireNotNull(call.deadline).beginInput())
                            sent++
                            release.await()
                            object : JSONObject() {
                                override fun toString(): String {
                                    now = encodedAt
                                    return super.toString()
                                }
                            }.put("ok", true)
                        },
                    )
                val first =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        withContext(PhoneComputerDeadline(1, { now })) { request.run(back) }
                    }
                val second = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { request.run(back) }
                assertFalse(second.isCompleted)
                release.complete(Unit)
                val initial = JSONObject(first.await().getString("output"))
                val followUp = second.await()
                if (encodedAt == 999L) {
                    assertTrue(initial.getBoolean("ok"))
                    assertEquals(0, followUp.getInt("exit_code"))
                    assertEquals(2, sent)
                } else {
                    assertEquals("timeout_outcome_unknown", initial.getString("code"))
                    assertEquals(1, followUp.getInt("exit_code"))
                    assertEquals(1, sent)
                }
            }
        }

    @Test fun openingAnotherGrantDoesNotReviveAnEarlierRequest() =
        runBlocking {
            fun access() =
                PhoneComputerAccess("account", "iris", "phone", PhoneProfileAccess()) { _, _, _, _ ->
                    error("stale call reached the screen")
                }
            val issuer = access()
            val replacement = access()
            val scope = PhoneCallScope("session", "epoch", NativeAdmission("run", 1))
            val detail = """{"action":"capture"}"""
            try {
                issuer.register()
                assertSame(issuer, PhoneComputerAccess.lookup("account", "iris"))
                assertNull(PhoneComputerAccess.lookup("account", "other"))
                assertNull(PhoneComputerAccess.lookup("other", "iris"))
                val request = requireNotNull(issuer.execution(scope, detail, valid = { true }))
                issuer.close()
                replacement.register()
                assertNull(issuer.execution(scope, detail, valid = { true }))
                assertTrue(runCatching { request.run(get) }.exceptionOrNull() is SecurityException)
            } finally {
                issuer.close()
                replacement.close()
            }
        }

    @Test fun removalAndImmediateReturnCannotReannounceOrExecuteTheOldGrant() =
        runBlocking {
            val grants = PhoneProfileGrants()
            grants.retain(listOf("iris", "lily"))
            val access = grants.capture("iris")
            val other = grants.capture("lily")
            var stops = 0
            val subscription = access.onRevoked { stops++ }
            val issuer = PhoneComputerAccess("account", "iris", "phone", access) { _, _, _, _ -> error("revoked read") }
            val scope = PhoneCallScope("s", "e", NativeAdmission("r", 1))
            val detail = """{"action":"capture"}"""
            try {
                issuer.register()
                val request = requireNotNull(issuer.execution(scope, detail, valid = { true }))
                grants.retain(listOf("lily"))
                grants.retain(listOf("lily", "iris"))
                assertEquals(1, stops)
                assertFalse(access.current)
                assertNotSame(access, grants.capture("iris"))
                assertSame(other, grants.capture("lily"))
                assertNull(PhoneComputerAccess.lookup("account", "iris"))
                assertNull(issuer.execution(scope, detail, valid = { true }))
                assertTrue(runCatching { request.run(get) }.exceptionOrNull() is SecurityException)
            } finally {
                subscription.dispose()
                issuer.close()
            }
        }

    @Test
    fun bothDragEndpointsMustBelongToTheSameVisibleFrameAndTheirExactIndices() {
        val view = dragView()
        val newer = PhoneComputerView(view.frame, view.pid)
        val limited = PhoneComputerView(view.frame, view.pid, token = view.token, count = 1)
        val valid = indexedDrag(view)
        val (from, to) = requireNotNull(view.locateDrag(valid))
        assertSame(view.frame.elements[0], from)
        assertSame(view.frame.elements[1], to)
        assertNull(newer.locateDrag(valid))
        assertNull(limited.locateDrag(valid))

        for ((field, index) in listOf("from_token" to 1, "to_token" to 2)) {
            assertNull(view.locateDrag(indexedDrag(view).put(field, newer.elementToken(index))))
            assertNull(view.locateDrag(indexedDrag(view).put(field, view.elementToken(3 - index))))
            assertNull(view.locateDrag(indexedDrag(view).apply { remove(field) }))
        }
        assertNull(view.locateDrag(indexedDrag(view).put("from_element", 0)))
        assertNull(view.locateDrag(indexedDrag(view).put("to_element", 4)))
        assertNull(view.locateDrag(indexedDrag(view).put("from_x", 22)))
        assertNull(view.locateDrag(indexedDrag(view).put("to_coordinate", JSONObject.NULL)))
        assertNotNull(newer.locateDrag(indexedDrag(newer)))
    }

    @Test fun numbersBelongToTheExactScreenAndCoordinatesUseTheSentImage() {
        val button = PhoneElement("0.1", PhoneRole.Button, "规格", "20 140 180 240")
        val checkBox = PhoneElement("0.2", PhoneRole.Button, "开启声音", "20 260 180 340", checkable = true, checked = true)
        val frame = PhoneFrame(17, 0, 0, listOf(button, checkBox), packageName = "shop")
        val pixels = PhonePixels(GuideVisualBox(20, 40, 420, 840), 200, 400, "hash", emptyList())
        val first = PhoneComputerView(frame, 2, pixels = pixels)
        val next = PhoneComputerView(frame, 2)
        val token = first.elementToken(1)
        assertSame(button, first.locate(1, token))
        assertNull(first.locate(2, token))
        assertNull(first.locate(1, null))
        assertNull(next.locate(1, token))
        assertEquals(GuideVisualBox(0, 50, 80, 100), pixels.inImage(requireNotNull(button.box())))
        assertEquals(101 to 191, pixels.fromImage(40, 75))
        assertNull(pixels.fromImage(200, 75))
        assertNull(pixels.fromImage(40, -1))
        val encodedJson = first.encode("shop", null, "ax")
        assertFalse(encodedJson.optBoolean("truncated", false))
        assertFalse(encodedJson.has("screenshot_width"))
        assertFalse(encodedJson.has("screenshot_height"))
        val encoded = encodedJson.getJSONArray("elements")
        assertEquals("AXButton", encoded.getJSONObject(0).getString("role"))
        assertEquals("AXCheckBox", encoded.getJSONObject(1).getString("role"))
        assertTrue(encoded.getJSONObject(1).getBoolean("checked"))
        val truncatedView = PhoneComputerView(frame.copy(truncated = true), 2, pixels = pixels)
        assertTrue(truncatedView.encode("shop", null, "ax").getBoolean("truncated"))
    }

    @Test fun tileRegionMatchesIgnoresChangesOutsideTheTargetBox() {
        val area = GuideVisualBox(0, 0, 1081, 2399)
        val tilesA = MutableList(VISUAL_TILE_COLS * VISUAL_TILE_ROWS) { "t$it" }
        val tilesB = tilesA.toMutableList()
        // Mutate top row (streaming message area) only.
        tilesB[0] = "changed-top"
        tilesB[1] = "changed-top-2"
        val pixelsA = PhonePixels(area, 540, 1199, "digest-a", emptyList(), tilesA)
        val pixelsB = PhonePixels(area, 540, 1199, "digest-b", emptyList(), tilesB)
        val bottomTarget = GuideVisualBox(100, 1950, 300, 2100)
        val topTarget = GuideVisualBox(10, 10, 180, 80)
        assertTrue(pixelsA.regionMatches(pixelsB, bottomTarget))
        assertFalse(pixelsA.regionMatches(pixelsB, topTarget))

        // Exact tile boundary check on non-divisible width using shared tileBounds().
        val colBounds = tileBounds(area.width, VISUAL_TILE_COLS)
        val boundaryTiles = tilesA.toMutableList()
        boundaryTiles[2] = "mutated-col-2"
        val pixelsC = PhonePixels(area, 540, 1199, "digest-c", emptyList(), boundaryTiles)
        val leftOfCol2 = GuideVisualBox(colBounds[1], 0, colBounds[2], 100)
        val touchesCol2 = GuideVisualBox(colBounds[2], 0, colBounds[2] + 1, 100)
        assertTrue(pixelsA.regionMatches(pixelsC, leftOfCol2))
        assertFalse(pixelsA.regionMatches(pixelsC, touchesCol2))

        // Without tile digests, fallback compares full digest.
        val noTilesA = PhonePixels(area, 540, 1199, "digest-a", emptyList())
        val noTilesB = PhonePixels(area, 540, 1199, "digest-b", emptyList())
        assertTrue(noTilesA.regionMatches(noTilesA, bottomTarget))
        assertFalse(noTilesA.regionMatches(noTilesB, bottomTarget))
    }

    private fun dragView(): PhoneComputerView {
        val rows =
            listOf(
                PhoneElement("0.1", PhoneRole.Button, "First", "0 0 100 80"),
                PhoneElement("0.2", PhoneRole.Button, "Second", "0 80 100 160"),
                PhoneElement("0.3", PhoneRole.Button, "Third", "0 160 100 240"),
            )
        return PhoneComputerView(PhoneFrame(1, 0, 0, rows, packageName = "example"), 3)
    }

    private fun indexedDrag(
        view: PhoneComputerView,
        end: Int = 2,
    ): JSONObject =
        JSONObject()
            .put("session", "hermes-0123456789ab")
            .put("from_element", 1)
            .put("to_element", end)
            .put("from_token", view.elementToken(1))
            .put("to_token", view.elementToken(end))

    @Test
    fun missingDragReferencesNeverReachTheControllerAndStopLaterWrites() =
        runBlocking {
            val view = dragView()
            val detail = """{"action":"drag","from_element":1,"to_element":2}"""
            val batch = """{"action":"run_steps","steps":[$detail,{"action":"type","text":"hi"}]}"""
            val next = script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}""")
            val calls = mutableListOf<String>()

            suspend fun reject(payload: JSONObject) {
                for (request in listOf(detail, batch)) {
                    val driver =
                        requireNotNull(
                            phoneComputerExecution(request, { true }) {
                                calls += it.name
                                JSONObject().put("ok", true)
                            },
                        )
                    val output = driver.run(script("drag", payload.toString())).getString("output")
                    assertEquals("stale_element", JSONObject(output).optString("code"))
                    assertFalse(output.contains(view.token))
                    assertTrue(driver.run(next).getString("output").contains("isError"))
                    assertTrue(driver.run(script("drag", indexedDrag(view).toString())).getString("output").contains("isError"))
                    assertTrue(calls.isEmpty())
                }
            }

            // v1.1.1 currently supplies the two indices without either view reference.
            reject(
                indexedDrag(view).apply {
                    remove("from_token")
                    remove("to_token")
                },
            )
            for (field in listOf("from_token", "to_token")) {
                for (value in listOf(null, JSONObject.NULL, 1, false, "", "  ")) {
                    reject(indexedDrag(view).put(field, value))
                }
            }
        }

    @Test
    fun coordinatesCannotCarryReferencesFromAnIndexedDrag() =
        runBlocking {
            val detail = """{"action":"drag","from_coordinate":[10,20],"to_coordinate":[30,40]}"""
            val points = """{"session":"hermes-0123456789ab","from_x":10,"from_y":20,"to_x":30,"to_y":40}"""
            var called = 0
            for (field in listOf("from_token", "to_token")) {
                val driver =
                    requireNotNull(
                        phoneComputerExecution(detail, { true }) {
                            called++
                            JSONObject().put("ok", true)
                        },
                    )
                val mixed = JSONObject(points).put(field, dragView().elementToken(1))
                assertTrue(driver.run(script("drag", mixed.toString())).getString("output").contains("isError"))
            }
            assertEquals(0, called)
        }

    @Test fun supportsUpstreamKeysHorizontalScrollLongPressDoubleClickAndDrag() =
        runBlocking {
            // Discovery lists new driver tools.
            val discoveryCall =
                requireNotNull(phoneComputerExecution("""{"action":"capture"}""", { true }) { JSONObject() })
            val toolsCmd = "source snapshot\neval 'cua-driver mcp --socket $socket\n\n__hermes_rc=0'\nexit 0"
            val toolsJson =
                JSONObject(discoveryCall.execute(toolsCmd, null, """{"method":"tools/list"}""", 10).getString("output"))
                    .getJSONObject("result")
                    .getJSONArray("tools")
            val toolList = (0 until toolsJson.length()).map { toolsJson.getJSONObject(it) }
            val toolNameList = toolList.map { it.getString("name") }
            assertEquals(1, toolNameList.count { it == "click" })
            assertFalse("right_click" in toolNameList)
            assertTrue("double_click" in toolNameList)
            assertTrue("drag" in toolNameList)
            val buttonEnum =
                toolList
                    .single { it.getString("name") == "click" }
                    .getJSONObject("inputSchema")
                    .getJSONObject("properties")
                    .getJSONObject("button")
                    .getJSONArray("enum")
            assertEquals(setOf("left", "right"), setOf(buttonEnum.getString(0), buttonEnum.getString(1)))

            // Keys: home, recents, overview, enter, return, back, esc.
            for (key in listOf("home", "recents", "overview", "enter", "return", "back", "escape", "esc")) {
                var seenKey: String? = null
                val call =
                    requireNotNull(
                        phoneComputerExecution("""{"action":"key","keys":"$key"}""", { true }) {
                            seenKey = it.args.getString("key")
                            JSONObject().put("ok", true)
                        },
                    )
                call.run(script("press_key", """{"session":"hermes-0123456789ab","key":"$key"}"""))
                assertEquals(key, seenKey)
            }

            // Scroll directions + amount bounds.
            for (dir in listOf("up", "down", "left", "right")) {
                var seenDir: String? = null
                val call =
                    requireNotNull(
                        phoneComputerExecution("""{"action":"scroll","direction":"$dir","amount":3}""", { true }) {
                            seenDir = it.args.getString("direction")
                            JSONObject().put("ok", true)
                        },
                    )
                call.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"$dir","amount":3}"""))
                assertEquals(dir, seenDir)
            }
            assertNull(phoneComputerExecution("""{"action":"scroll","direction":"left","amount":12}""", { true }) { JSONObject() })
            assertNull(phoneComputerExecution("""{"action":"scroll","direction":"left","amount":0}""", { true }) { JSONObject() })
            var badAmountCalls = 0
            val inRangeScroll =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"left","amount":10}""", { true }) {
                        badAmountCalls++
                        JSONObject().put("ok", true)
                    },
                )
            inRangeScroll.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"left","amount":12}"""))
            assertEquals(0, badAmountCalls)
            inRangeScroll.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"left","amount":10}"""))
            assertEquals(1, badAmountCalls)

            // When request specifies amount, omitting amount in driver payload must be rejected.
            var omittedAmountCalls = 0
            val reqWithAmount =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down","amount":3}""", { true }) {
                        omittedAmountCalls++
                        JSONObject()
                    },
                )
            reqWithAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down"}"""))
            assertEquals(0, omittedAmountCalls)

            // When request omits amount, only omitted or amount=1 or 3 is allowed in driver payload.
            var defaultScrollCalls = 0
            val reqWithoutAmount =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        defaultScrollCalls++
                        JSONObject().put("ok", true)
                    },
                )
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":0}"""))
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":2}"""))
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":4}"""))
            assertEquals(0, defaultScrollCalls)
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":1}"""))
            assertEquals(1, defaultScrollCalls)
            val reqWithoutAmount2 =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        defaultScrollCalls++
                        JSONObject().put("ok", true)
                    },
                )
            reqWithoutAmount2.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":3}"""))
            assertEquals(2, defaultScrollCalls)
            val reqWithoutAmount3 =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        defaultScrollCalls++
                        JSONObject().put("ok", true)
                    },
                )
            reqWithoutAmount3.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down"}"""))
            assertEquals(3, defaultScrollCalls)

            // right_click (v1.1.1 routes through click + button="right") & click(button="right") & double_click.
            assertNull(
                phoneComputerExecution("""{"action":"right_click","element":2,"button":"left"}""", { true }) { JSONObject() },
            )
            var rightClickCalls = 0
            val rightClick =
                requireNotNull(
                    phoneComputerExecution("""{"action":"right_click","element":2}""", { true }) {
                        rightClickCalls++
                        JSONObject().put("ok", true)
                    },
                )
            assertTrue(
                rightClick
                    .run(script("right_click", """{"session":"hermes-0123456789ab","element_index":2}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertTrue(
                rightClick
                    .run(script("click", """{"session":"hermes-0123456789ab","element_index":2,"button":"left"}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertFalse(
                rightClick
                    .run(script("click", """{"session":"hermes-0123456789ab","element_index":2,"button":"right"}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertEquals(1, rightClickCalls)

            var clickRightCalls = 0
            val clickRight =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":2,"button":"right"}""", { true }) {
                        clickRightCalls++
                        JSONObject().put("ok", true)
                    },
                )
            clickRight.run(script("click", """{"session":"hermes-0123456789ab","element_index":2,"button":"right"}"""))
            assertEquals(1, clickRightCalls)

            assertNull(
                phoneComputerExecution("""{"action":"double_click","coordinate":[40,80],"button":"right"}""", { true }) { JSONObject() },
            )
            var doubleClickCalls = 0
            val doubleClick =
                requireNotNull(
                    phoneComputerExecution("""{"action":"double_click","coordinate":[40,80]}""", { true }) {
                        doubleClickCalls++
                        JSONObject().put("ok", true)
                    },
                )
            assertTrue(
                doubleClick
                    .run(script("double_click", """{"session":"hermes-0123456789ab","x":40,"y":80,"button":"right"}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertFalse(
                doubleClick
                    .run(script("double_click", """{"session":"hermes-0123456789ab","x":40,"y":80}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertEquals(1, doubleClickCalls)

            // drag by elements and by coordinates; mismatched coordinates rejected.
            val dragView = dragView()
            var dragElCalls = 0

            fun dragDriver() =
                requireNotNull(
                    phoneComputerExecution("""{"action":"drag","from_element":1,"to_element":3}""", { true }) {
                        dragElCalls++
                        JSONObject().put("ok", true)
                    },
                )

            dragDriver().run(script("drag", indexedDrag(dragView, 3).toString()))
            assertEquals(1, dragElCalls)
            // Use a fresh execution for each mixed request. A spent grant rejects even valid calls.
            for (extra in listOf("bad", 10)) {
                val mixed = indexedDrag(dragView, 3).put("from_x", extra)
                assertTrue(dragDriver().run(script("drag", mixed.toString())).getString("output").contains("isError"))
            }
            assertEquals(1, dragElCalls)
            // Malformed non-integer from_element alongside valid coords must also be rejected.
            var mixedBadElCalls = 0
            val dragCoordForElTest =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"drag","from_x":10,"from_y":20,"to_x":200,"to_y":300}""",
                        { true },
                    ) {
                        mixedBadElCalls++
                        JSONObject().put("ok", true)
                    },
                )
            dragCoordForElTest.run(
                script("drag", """{"session":"hermes-0123456789ab","from_element":"bad","from_x":10,"from_y":20,"to_x":200,"to_y":300}"""),
            )
            assertEquals(0, mixedBadElCalls)

            var dragCoordCalls = 0
            val dragCoord =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"drag","from_x":10,"from_y":20,"to_x":200,"to_y":300}""",
                        { true },
                    ) {
                        dragCoordCalls++
                        JSONObject().put("ok", true)
                    },
                )
            dragCoord.run(script("drag", """{"session":"hermes-0123456789ab","from_x":10,"from_y":20,"to_x":201,"to_y":300}"""))
            assertEquals(0, dragCoordCalls)
            dragCoord.run(script("drag", """{"session":"hermes-0123456789ab","from_x":10,"from_y":20,"to_x":200,"to_y":300}"""))
            assertEquals(1, dragCoordCalls)
        }

    @Test fun noConsentForUnknownCommandsOrCoordinateMismatch() =
        runBlocking {
            var calls = 0
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":1}""", { true }) {
                        calls++
                        JSONObject()
                    },
                )
            call.run(click.replace("index\":1", "index\":2"))
            call.run(click.replace("call click", "call type_text"))
            call.run(click.replace(" --socket", " && foo --socket"))
            call.run("echo " + click.replace("\n", " "))
            assertEquals(0, calls)
        }

    @Test fun preReadVerificationAndDeliveryModeContractMatchV111() =
        runBlocking {
            val fgClick =
                script(
                    "click",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,""" +
                        """"element_index":1,"button":"left","delivery_mode":"foreground"}""",
                )
            val seen = mutableListOf<Pair<String, Boolean>>()
            val clickAfter =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"click","element":1,"delivery_mode":"foreground","capture_after":true}""",
                        { true },
                    ) {
                        seen += it.name to it.after
                        JSONObject().put("ok", true)
                    },
                )
            // Bounded pre-read succeeds once for foreground indexed click without consuming capture_after.
            val desktop = script("get_desktop_state", """{"session":"hermes-0123456789ab"}""")
            assertTrue(clickAfter.run(desktop).getString("output").contains("isError"))
            assertFalse(clickAfter.run(get).getString("output").contains("isError"))
            assertTrue(clickAfter.run(get).getString("output").contains("isError"))
            assertFalse(clickAfter.run(fgClick).getString("output").contains("isError"))
            assertFalse(clickAfter.run(get).getString("output").contains("isError"))
            assertTrue(clickAfter.run(get).getString("output").contains("isError"))
            assertEquals(
                listOf("get_window_state" to false, "click" to false, "get_window_state" to true),
                seen,
            )

            // Non-eligible actions refuse pre-read get_window_state.
            for (nonEligible in listOf(
                """{"action":"click","element":1}""",
                """{"action":"click","element":1,"delivery_mode":"background"}""",
                """{"action":"click","coordinate":[10,20],"delivery_mode":"foreground"}""",
                """{"action":"type","text":"hi","delivery_mode":"foreground"}""",
                """{"action":"key","keys":"enter","delivery_mode":"foreground"}""",
                """{"action":"scroll","direction":"down","delivery_mode":"foreground"}""",
            )) {
                var preReadHits = 0
                val exec =
                    requireNotNull(
                        phoneComputerExecution(nonEligible, { true }) {
                            preReadHits++
                            JSONObject().put("ok", true)
                        },
                    )
                assertTrue(nonEligible, exec.run(get).getString("output").contains("isError"))
                assertEquals(nonEligible, 0, preReadHits)
            }

            // Foreground indexed drag allows 1 pre-read then matching drag.
            val dragSeen = mutableListOf<String>()
            val fgDrag =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"drag","from_element":1,"to_element":2,"delivery_mode":"foreground"}""",
                        { true },
                    ) {
                        dragSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(fgDrag.run(get).getString("output").contains("isError"))
            assertTrue(fgDrag.run(get).getString("output").contains("isError"))
            val dragPayload = indexedDrag(dragView()).put("delivery_mode", "foreground").toString()
            assertFalse(fgDrag.run(script("drag", dragPayload)).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state", "drag"), dragSeen)

            // Failed, throwing, and oversized pre-reads each seal subsequent writes on single action and run_steps.
            for (batch in listOf(false, true)) {
                val spec =
                    if (batch) {
                        """{"action":"run_steps","delivery_mode":"foreground","steps":[{"action":"click","element":1}]}"""
                    } else {
                        """{"action":"click","element":1,"delivery_mode":"foreground"}"""
                    }
                val failSeen = mutableListOf<String>()
                val failExec =
                    requireNotNull(
                        phoneComputerExecution(spec, { true }) {
                            failSeen += it.name
                            JSONObject().put("ok", false).put("isError", true)
                        },
                    )
                val failOut = failExec.run(get).getString("output")
                assertTrue(JSONObject(failOut).optBoolean("isError"))
                assertTrue(failExec.run(fgClick).getString("output").contains("isError"))
                assertEquals(listOf("get_window_state"), failSeen)

                val throwSeen = mutableListOf<String>()
                val throwExec =
                    requireNotNull(
                        phoneComputerExecution(spec, { true }) {
                            throwSeen += it.name
                            error("boom")
                        },
                    )
                assertTrue(runCatching { throwExec.run(get) }.isFailure)
                assertTrue(throwExec.run(fgClick).getString("output").contains("isError"))
                assertEquals(listOf("get_window_state"), throwSeen)

                val hugeSeen = mutableListOf<String>()
                val hugeExec =
                    requireNotNull(
                        phoneComputerExecution(spec, { true }) {
                            hugeSeen += it.name
                            JSONObject().put("ok", true).put("blob", "x".repeat(1_048_577))
                        },
                    )
                assertTrue(hugeExec.run(get).getString("output").contains("isError"))
                assertTrue(hugeExec.run(fgClick).getString("output").contains("isError"))
                assertEquals(listOf("get_window_state"), hugeSeen)
            }

            // run_steps accepts top-level delivery_mode, inherits to all steps, and rejects per-step override.
            assertNull(
                phoneComputerExecution(
                    """{"action":"run_steps","steps":[{"action":"click","element":1,"delivery_mode":"foreground"}]}""",
                    { true },
                ) { JSONObject() },
            )
            assertNull(
                phoneComputerExecution(
                    """{"action":"run_steps","delivery_mode":"bogus","steps":[{"action":"click","element":1}]}""",
                    { true },
                ) { JSONObject() },
            )
            val skipBatchSeen = mutableListOf<String>()
            val skipBatch =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","delivery_mode":"foreground","steps":[""" +
                            """{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        skipBatchSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            // Step 0 click skips pre-read; step 1 type still refuses pre-read and requires inherited foreground mode.
            assertFalse(skipBatch.run(fgClick).getString("output").contains("isError"))
            assertTrue(skipBatch.run(get).getString("output").contains("isError"))
            val typeBg = script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}""")
            val typeFg = script("type_text", """{"session":"hermes-0123456789ab","text":"hi","delivery_mode":"foreground"}""")
            assertTrue(skipBatch.run(typeBg).getString("output").contains("isError"))
            assertEquals(listOf("click"), skipBatchSeen)
            val batchOkSeen = mutableListOf<String>()
            val batchOk =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","delivery_mode":"foreground","steps":[""" +
                            """{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        batchOkSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(batchOk.run(get).getString("output").contains("isError"))
            assertFalse(batchOk.run(fgClick).getString("output").contains("isError"))
            assertTrue(batchOk.run(get).getString("output").contains("isError"))
            assertFalse(batchOk.run(typeFg).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state", "click", "type_text"), batchOkSeen)

            // driverTools advertises delivery_mode enum on control actions.
            val mcpList = "source snapshot\neval 'cua-driver mcp --socket $socket\n__hermes_rc=0'\nexit 0"
            val toolsOut =
                clickAfter.execute(
                    mcpList,
                    null,
                    """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                    20,
                )
            val tools = JSONObject(toolsOut.getString("output")).getJSONObject("result").getJSONArray("tools")
            val clickSchema =
                (0 until tools.length())
                    .map { tools.getJSONObject(it) }
                    .single { it.getString("name") == "click" }
                    .getJSONObject("inputSchema")
                    .getJSONObject("properties")
                    .getJSONObject("delivery_mode")
                    .getJSONArray("enum")
            assertEquals(setOf("background", "foreground"), setOf(clickSchema.getString(0), clickSchema.getString(1)))

            // Symmetric delivery_mode matching for foreground and background/omitted.
            var fgCalls = 0
            val fgReq =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":1,"delivery_mode":"foreground"}""", { true }) {
                        fgCalls++
                        JSONObject().put("ok", true)
                    },
                )
            val badMode = script("click", """{"session":"hermes-0123456789ab","element_index":1,"delivery_mode":"other"}""")
            val wrongMode = script("click", """{"session":"hermes-0123456789ab","element_index":1,"delivery_mode":"background"}""")
            assertTrue(fgReq.run(badMode).getString("output").contains("isError"))
            assertTrue(fgReq.run(wrongMode).getString("output").contains("isError"))
            assertTrue(fgReq.run(click).getString("output").contains("isError"))
            assertFalse(fgReq.run(fgClick).getString("output").contains("isError"))
            assertEquals(1, fgCalls)

            for (bgSpec in listOf(
                """{"action":"click","element":1}""",
                """{"action":"click","element":1,"delivery_mode":"background"}""",
            )) {
                var bgCalls = 0
                val bgReq =
                    requireNotNull(
                        phoneComputerExecution(bgSpec, { true }) {
                            bgCalls++
                            JSONObject().put("ok", true)
                        },
                    )
                assertTrue(bgSpec, bgReq.run(fgClick).getString("output").contains("isError"))
                assertFalse(bgSpec, bgReq.run(click).getString("output").contains("isError"))
                assertEquals(bgSpec, 1, bgCalls)
            }
            assertNull(
                phoneComputerExecution("""{"action":"click","element":1,"delivery_mode":"bogus"}""", { true }) { JSONObject() },
            )
        }

    @Test fun nextScrollStepEnforcesSameWindowContainerAndHaltsOnFailure() =
        runBlocking {
            val primary =
                PhoneElement(
                    path = "0.0",
                    role = PhoneRole.Scroll,
                    label = "页面",
                    bounds = "0 100 1080 900",
                    steps = setOf(PhoneStep.Forward),
                )
            val secondary =
                PhoneElement(
                    path = "0.1",
                    role = PhoneRole.Scroll,
                    label = "页面",
                    bounds = "0 1000 1080 1800",
                    steps = setOf(PhoneStep.Forward),
                )
            val initial =
                PhoneFrame(
                    window = 1,
                    display = 0,
                    rotation = 0,
                    elements = listOf(primary, secondary),
                    truncated = false,
                    packageName = "com.example.shop",
                )
            val continued = decideNextScrollStep(initial, primary, PhoneStep.Forward, initial, live = true, permitted = true)
            assertTrue(continued is NextScrollDecision.Continue)
            assertEquals(primary.path, (continued as NextScrollDecision.Continue).target.path)

            val primaryAtEdge = primary.copy(steps = setOf(PhoneStep.Backward))
            val edgeFrame = initial.copy(elements = listOf(primaryAtEdge, secondary))
            assertSame(
                NextScrollDecision.ReachedEdge,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, edgeFrame, live = true, permitted = true),
            )

            // Disabled or indeterminate container with no opposite direction fails stale instead of reached_edge.
            val disabledFrame = initial.copy(elements = listOf(primary.copy(steps = emptySet()), secondary))
            assertSame(
                NextScrollDecision.Stale,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, disabledFrame, live = true, permitted = true),
            )

            // Missing bounds on either anchor or refreshed match fails closed to stale.
            val missingBoxFrame = initial.copy(elements = listOf(primary.copy(bounds = ""), secondary))
            assertSame(
                NextScrollDecision.Stale,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, missingBoxFrame, live = true, permitted = true),
            )

            // Disjoint second "页面" container must not be hijacked if primary disappears.
            val onlySecondary = initial.copy(elements = listOf(secondary))
            assertSame(
                NextScrollDecision.Stale,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, onlySecondary, live = true, permitted = true),
            )

            // Window or package switch fails stale even while permitted.
            assertSame(
                NextScrollDecision.Stale,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, initial.copy(window = 2), live = true, permitted = true),
            )
            assertSame(
                NextScrollDecision.Stale,
                decideNextScrollStep(
                    initial,
                    primary,
                    PhoneStep.Forward,
                    initial.copy(packageName = "com.other.app"),
                    live = true,
                    permitted = true,
                ),
            )
            assertSame(
                NextScrollDecision.Stale,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, null, live = true, permitted = true),
            )
            assertSame(
                NextScrollDecision.Restricted,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, initial, live = false, permitted = true),
            )
            assertSame(
                NextScrollDecision.Restricted,
                decideNextScrollStep(initial, primary, PhoneStep.Forward, initial, live = true, permitted = false),
            )

            // Any scroll failure, suspected_noop, or unverifiable outcome seals subsequent writes in run_steps.
            val scrollCmd =
                script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":2}""")
            val typeCmd = script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}""")
            val sealingOutcomes =
                listOf(
                    "stale_element" to
                        JSONObject().put("isError", true).put("ok", false).put("code", "stale_element"),
                    "not_allowed" to
                        JSONObject()
                            .put("isError", true)
                            .put("ok", false)
                            .put("code", "not_allowed")
                            .put("effect", "unverifiable")
                            .put("steps_executed", 1),
                    "timeout_outcome_unknown" to
                        JSONObject()
                            .put("isError", true)
                            .put("ok", false)
                            .put("code", "timeout_outcome_unknown")
                            .put("steps_executed", 1),
                    "already_at_edge" to
                        JSONObject()
                            .put("isError", true)
                            .put("ok", false)
                            .put("code", "already_at_edge")
                            .put("steps_executed", 0)
                            .put("reached_edge", true),
                    "no_scroll_target" to
                        JSONObject()
                            .put("isError", true)
                            .put("ok", false)
                            .put("code", "no_scroll_target")
                            .put("steps_executed", 0),
                    "scroll_outcome_unverifiable" to
                        JSONObject()
                            .put("isError", true)
                            .put("ok", false)
                            .put("code", "scroll_outcome_unverifiable")
                            .put("effect", "unverifiable")
                            .put("verified", false)
                            .put("steps_executed", 1),
                    "suspected_noop" to
                        JSONObject()
                            .put("ok", true)
                            .put("effect", "suspected_noop")
                            .put("verified", false)
                            .put("steps_executed", 1)
                            .put("no_progress_observed", true),
                    "unverifiable_ok" to
                        JSONObject()
                            .put("ok", true)
                            .put("effect", "unverifiable")
                            .put("verified", false)
                            .put("steps_executed", 1),
                )
            for ((label, payload) in sealingOutcomes) {
                val calls = mutableListOf<String>()
                val batch =
                    requireNotNull(
                        phoneComputerExecution(
                            """{"action":"run_steps","steps":[{"action":"scroll","direction":"down","amount":2},""" +
                                """{"action":"type","text":"hi"}]}""",
                            { true },
                        ) {
                            calls += it.name
                            JSONObject(payload.toString())
                        },
                    )
                val out = batch.run(scrollCmd).getString("output")
                assertTrue(label, out.contains(payload.optString("code", payload.optString("effect"))))
                assertTrue(label, batch.run(typeCmd).getString("output").contains("isError"))
                assertEquals(label, listOf("scroll"), calls)
            }

            // Positive confirmed scroll allows subsequent step in run_steps.
            val positiveCalls = mutableListOf<String>()
            val positiveBatch =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"scroll","direction":"down","amount":2},""" +
                            """{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        positiveCalls += it.name
                        JSONObject()
                            .put("ok", true)
                            .put("effect", "confirmed")
                            .put("verified", true)
                            .put("steps_executed", 1)
                    },
                )
            assertTrue(positiveBatch.run(scrollCmd).getString("output").contains("confirmed"))
            assertFalse(positiveBatch.run(typeCmd).getString("output").contains("isError"))
            assertEquals(listOf("scroll", "type_text"), positiveCalls)
        }

    private val refreshButton =
        PhoneElement("0.4", PhoneRole.Button, "查看详情", "20 100 160 170", setOf(PhoneStep.Open))
    private val stableWindow = PhoneFrame(8, 0, 0, listOf(refreshButton), packageName = "demo.catalog")

    @Test fun ordinaryAxButtonMayReacquireBeforeSubmissionButNeverReplayAResult() {
        for (result in PhoneSubmission.entries) {
            val read = GuideTargetRead(stableWindow, refreshButton, PhoneStep.Open, allowSameFrameRetry = true)
            var reads = 0
            var submissions = 0
            val actual =
                runBoundedReadAttempts {
                    val rebuilt = stableWindow.copy(elements = listOf(refreshButton.copy()))
                    read.attempt(rebuilt, { ++reads == 2 }) { index ->
                        assertEquals(0, index)
                        submissions++
                        result
                    }
                }
            assertEquals(result, actual)
            assertEquals(2, reads)
            assertEquals(1, submissions)
        }
    }

    @Test fun failedRefreshHasOnlyOneExtraReadWithinOriginalBudget() {
        for (budget in 1..3) {
            val read = GuideTargetRead(stableWindow, refreshButton, PhoneStep.Open, allowSameFrameRetry = true)
            var reads = 0
            val result =
                runBoundedReadAttempts<PhoneSubmission>(maxAttempts = budget) {
                    read.attempt(stableWindow, {
                        reads++
                        false
                    }) { error("No fresh node") }
                }
            assertNull(result)
            assertEquals(minOf(2, budget), reads)
        }
    }

    @Test fun changedFrameAfterNodeLossCannotUseFallbackByLabelOrPosition() {
        val target = refreshButton
        val page = stableWindow
        val changes =
            listOf(
                page.copy(packageName = "other.catalog"),
                page.copy(window = 9),
                page.copy(display = 1),
                page.copy(rotation = 1),
                page.copy(truncated = true),
                page.copy(hasVisibleEditable = true),
                page.copy(destructiveDialog = true),
                page.copy(redactedBoxes = listOf(GuideVisualBox(30, 100, 90, 120))),
                page.copy(elements = listOf(target.copy(path = "0.5"))),
                page.copy(elements = listOf(target.copy(bounds = "20 105 160 175"))),
                page.copy(elements = listOf(target.copy(checkable = true, checked = true))),
                page.copy(elements = listOf(target.copy(steps = emptySet()))),
                page.copy(elements = listOf(target, target.copy(path = "0.3"))),
                page.copy(elements = listOf(target, PhoneElement("0.7", PhoneRole.Text, "新提示", "20 200 90 225"))),
            )
        for (changed in changes) {
            val read = GuideTargetRead(page, target, PhoneStep.Open, allowSameFrameRetry = true)
            val initial = read.attempt(page, { false }) { error("Detached") }
            assertSame(ReadAttemptResult.Retry, initial)
            val second = read.attempt(changed, { error("Changed page") }) { error("No fallback") }
            assertEquals(ReadAttemptResult.Done<PhoneSubmission>(null), second)
        }
    }

    @Test fun nonAxOrSensitiveOrAmbiguousTargetsCannotGetAnExtraRead() {
        fun denied(
            target: PhoneElement = refreshButton,
            step: PhoneStep = PhoneStep.Open,
            page: PhoneFrame = stableWindow.copy(elements = listOf(target)),
            allowed: Boolean = true,
        ) {
            val read = GuideTargetRead(page, target, step, allowSameFrameRetry = allowed)
            val result = read.attempt(page, { false }) { error("Detached") }
            assertEquals(ReadAttemptResult.Done<PhoneSubmission>(null), result)
        }
        denied(allowed = false)
        denied(refreshButton.copy(label = ""))
        denied(refreshButton.copy(label = "确认"))
        denied(refreshButton.copy(label = "提交订单"))
        denied(refreshButton.copy(checkable = true, checked = true))
        denied(refreshButton.copy(role = PhoneRole.Editor))
        denied(page = stableWindow.copy(hasVisibleEditable = true))
        denied(page = stableWindow.copy(destructiveDialog = true))
        denied(page = stableWindow.copy(redactedBoxes = listOf(GuideVisualBox(1, 1, 8, 8))))
        denied(page = stableWindow.copy(truncated = true))
        denied(page = stableWindow.copy(elements = listOf(refreshButton, refreshButton.copy(path = "0.5"))))
        for (step in PhoneStep.entries - PhoneStep.Open) denied(refreshButton.copy(steps = setOf(step)), step)
    }

    @Test fun streamingSiblingTextTickMayReacquireUnchangedPlainButtonWithSameButtonGuard() {
        val target = refreshButton
        val page = stableWindow
        val ticked =
            page.copy(
                elements =
                    listOf(
                        PhoneElement("0.1", PhoneRole.Text, "聊天会话 · 实时更新 #2", "20 20 300 70"),
                        target.copy(path = "0.5"),
                    ),
            )
        for (result in PhoneSubmission.entries) {
            val read =
                GuideTargetRead(
                    expected = page,
                    element = target,
                    step = PhoneStep.Open,
                    allowSameFrameRetry = false,
                    allowSameButtonRetry = true,
                )
            var reads = 0
            var submissions = 0
            val actual =
                runBoundedReadAttempts {
                    read.attempt(ticked, { ++reads == 2 }) { idx ->
                        assertEquals(1, idx)
                        submissions++
                        result
                    }
                }
            assertEquals(result, actual)
            assertEquals(2, reads)
            assertEquals(1, submissions)
        }
        val forbiddenChanges =
            listOf(
                ticked.copy(packageName = "other.catalog"),
                ticked.copy(window = 9),
                ticked.copy(rotation = 1),
                ticked.copy(truncated = true),
                ticked.copy(hasVisibleEditable = true),
                ticked.copy(destructiveDialog = true),
                ticked.copy(redactedBoxes = listOf(GuideVisualBox(30, 100, 90, 120))),
                ticked.copy(elements = listOf(target.copy(bounds = "20 105 160 175"))),
                ticked.copy(elements = listOf(target.copy(steps = emptySet()))),
                ticked.copy(elements = listOf(target.copy(checkable = true, checked = true))),
                ticked.copy(elements = listOf(target, target.copy(path = "0.9"))),
                // Overlapping forbidden sibling text or new overlapping button/editor must fail closed.
                ticked.copy(
                    elements =
                        listOf(
                            target,
                            PhoneElement("0.8", PhoneRole.Text, "删除", "40 110 140 160"),
                        ),
                ),
                ticked.copy(
                    elements =
                        listOf(
                            target,
                            PhoneElement("0.8", PhoneRole.Button, "详情", "40 110 140 160"),
                        ),
                ),
                ticked.copy(
                    elements =
                        listOf(
                            target,
                            PhoneElement("0.8", PhoneRole.Editor, "备注", "40 110 140 160"),
                        ),
                ),
                ticked.copy(
                    elements =
                        listOf(
                            target.copy(fullLabelDigest = "different-digest"),
                        ),
                ),
            )
        for (changed in forbiddenChanges) {
            val read =
                GuideTargetRead(
                    expected = page,
                    element = target,
                    step = PhoneStep.Open,
                    allowSameFrameRetry = false,
                    allowSameButtonRetry = true,
                )
            assertSame(ReadAttemptResult.Retry, read.attempt(page, { false }) { error("Detached") })
            assertEquals(ReadAttemptResult.Done<PhoneSubmission>(null), read.attempt(changed, { error("Blocked") }) { error("Blocked") })
        }
        val somChecker =
            GuideTargetRead(
                expected = page,
                element = target,
                step = PhoneStep.Open,
                allowSameFrameRetry = false,
                allowSameButtonRetry = true,
            )
        assertTrue(somChecker.canReacquireForSom(ticked))
        assertFalse(
            somChecker.canReacquireForSom(
                ticked.copy(elements = listOf(target, PhoneElement("0.8", PhoneRole.Text, "提交订单", "40 110 140 160"))),
            ),
        )
    }

    @Test fun aSuccessfulRefreshKeepsTheExistingSingleSubmitPath() {
        val read = GuideTargetRead(stableWindow, refreshButton, PhoneStep.Open, allowSameFrameRetry = false)
        val moved = stableWindow.copy(elements = listOf(refreshButton.copy(path = "0.7")))
        var calls = 0
        val result =
            runBoundedReadAttempts {
                read.attempt(moved, { true }) {
                    calls++
                    PhoneSubmission.Unconfirmed
                }
            }
        assertEquals(PhoneSubmission.Unconfirmed, result)
        assertEquals(1, calls)
    }

    @Test fun boundedReadAttemptsRetriesOnlyTransientMutationsAndFailsClosed() {
        var transientCalls = 0
        val recovered =
            runBoundedReadAttempts { idx ->
                transientCalls++
                if (idx == 0) ReadAttemptResult.Retry else ReadAttemptResult.Done("ok")
            }
        assertEquals("ok", recovered)
        assertEquals(2, transientCalls)

        var securityCalls = 0
        val denied =
            runBoundedReadAttempts<String> {
                securityCalls++
                ReadAttemptResult.Done(null)
            }
        assertNull(denied)
        assertEquals(1, securityCalls)

        var retryCalls = 0
        val exhausted =
            runBoundedReadAttempts<String>(maxAttempts = 3) {
                retryCalls++
                ReadAttemptResult.Retry
            }
        assertNull(exhausted)
        assertEquals(3, retryCalls)
    }

    @Test fun setValuePreReadMatchesV111WithoutDeliveryMode() =
        runBlocking {
            val setNoMode =
                script(
                    "set_value",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"element_index":1,"value":"abc"}""",
                )
            val setFgMode =
                script(
                    "set_value",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,""" +
                        """"element_index":1,"value":"abc","delivery_mode":"foreground"}""",
                )

            // Default/background set_value allows 1 pre-read; refusing delivery_mode seals the execution.
            val singleSeen = mutableListOf<String>()
            val single =
                requireNotNull(
                    phoneComputerExecution("""{"action":"set_value","element":1,"value":"abc"}""", { true }) {
                        singleSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(single.run(get).getString("output").contains("isError"))
            assertTrue(single.run(get).getString("output").contains("isError"))
            assertTrue(single.run(setFgMode).getString("output").contains("isError"))
            assertTrue(single.run(setNoMode).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state"), singleSeen)

            // Clean pre-read followed by set_value without delivery_mode succeeds once.
            val cleanSeen = mutableListOf<String>()
            val cleanSingle =
                requireNotNull(
                    phoneComputerExecution("""{"action":"set_value","element":1,"value":"abc"}""", { true }) {
                        cleanSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(cleanSingle.run(get).getString("output").contains("isError"))
            assertFalse(cleanSingle.run(setNoMode).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state", "set_value"), cleanSeen)

            // get_desktop_state is strictly vision-only and must be refused under ax/som/default capture modes.
            val desktop = script("get_desktop_state", """{"session":"hermes-0123456789ab"}""")
            for (deniedSpec in listOf(
                """{"action":"capture","mode":"ax"}""",
                """{"action":"capture","mode":"som"}""",
                """{"action":"capture"}""",
            )) {
                val exec = requireNotNull(phoneComputerExecution(deniedSpec, { true }) { error("must refuse $deniedSpec") })
                assertTrue(exec.run(desktop).getString("output").contains("isError"))
            }
            val visionModes = mutableListOf<String>()
            val visionExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"capture","mode":"vision"}""", { true }) {
                        visionModes += it.mode
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(visionExec.run(desktop).getString("output").contains("isError"))
            assertEquals(listOf("vision"), visionModes)

            // Failed pre-read before set_value seals the subsequent write.
            val failSeen = mutableListOf<String>()
            val failExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"set_value","element":1,"value":"abc"}""", { true }) {
                        failSeen += it.name
                        JSONObject().put("ok", false).put("isError", true)
                    },
                )
            val failOut = failExec.run(get).getString("output")
            assertTrue(JSONObject(failOut).optBoolean("isError"))
            assertTrue(failExec.run(setNoMode).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state"), failSeen)

            // Foreground run_steps: wrong set_value delivery_mode seals the batch after pre-read.
            val batchSpec =
                """{"action":"run_steps","delivery_mode":"foreground","steps":[""" +
                    """{"action":"set_value","element":1,"value":"abc"},{"action":"key","keys":"enter"}]}"""
            val keyNoMode = script("press_key", """{"session":"hermes-0123456789ab","key":"enter"}""")
            val keyFgMode =
                script("press_key", """{"session":"hermes-0123456789ab","key":"enter","delivery_mode":"foreground"}""")

            val badSetSeen = mutableListOf<String>()
            val badSetBatch =
                requireNotNull(
                    phoneComputerExecution(batchSpec, { true }) {
                        badSetSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(badSetBatch.run(get).getString("output").contains("isError"))
            assertTrue(badSetBatch.run(setFgMode).getString("output").contains("isError"))
            assertTrue(badSetBatch.run(setNoMode).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state"), badSetSeen)

            // Foreground run_steps: valid set_value followed by omitted key delivery_mode seals the batch.
            val badKeySeen = mutableListOf<String>()
            val badKeyBatch =
                requireNotNull(
                    phoneComputerExecution(batchSpec, { true }) {
                        badKeySeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(badKeyBatch.run(get).getString("output").contains("isError"))
            assertFalse(badKeyBatch.run(setNoMode).getString("output").contains("isError"))
            assertTrue(badKeyBatch.run(keyNoMode).getString("output").contains("isError"))
            assertTrue(badKeyBatch.run(keyFgMode).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state", "set_value"), badKeySeen)

            // Foreground run_steps: happy path runs pre-read, set_value without mode, then foreground press_key.
            val batchSeen = mutableListOf<String>()
            val batch =
                requireNotNull(
                    phoneComputerExecution(batchSpec, { true }) {
                        batchSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(batch.run(get).getString("output").contains("isError"))
            assertFalse(batch.run(setNoMode).getString("output").contains("isError"))
            assertFalse(batch.run(keyFgMode).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state", "set_value", "press_key"), batchSeen)

            // driverTools does not advertise delivery_mode on set_value.
            val mcpList = "source snapshot\neval 'cua-driver mcp --socket $socket\n__hermes_rc=0'\nexit 0"
            val toolsOut =
                single.execute(
                    mcpList,
                    null,
                    """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                    20,
                )
            val tools = JSONObject(toolsOut.getString("output")).getJSONObject("result").getJSONArray("tools")
            val setValueProps =
                (0 until tools.length())
                    .map { tools.getJSONObject(it) }
                    .single { it.getString("name") == "set_value" }
                    .getJSONObject("inputSchema")
                    .getJSONObject("properties")
            assertFalse(setValueProps.has("delivery_mode"))
        }

    @Test fun preReadPreservesAxModeAndFlagsIsPreRead() =
        runBlocking {
            val recorded = mutableListOf<Triple<String, String, Boolean>>()
            val exec =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"click","element":1,"delivery_mode":"foreground","capture_after":true}""",
                        { true },
                    ) {
                        recorded += Triple(it.name, it.mode, it.isPreRead)
                        JSONObject().put("ok", true)
                    },
                )
            val preAx = script("get_window_state", """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"include_screenshot":false}""")
            val fgClick =
                script(
                    "click",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,""" +
                        """"element_index":1,"button":"left","delivery_mode":"foreground"}""",
                )
            assertFalse(exec.run(preAx).getString("output").contains("isError"))
            assertFalse(exec.run(fgClick).getString("output").contains("isError"))
            assertFalse(exec.run(get).getString("output").contains("isError"))
            assertEquals(
                listOf(
                    Triple("get_window_state", "som", true),
                    Triple("click", "som", false),
                    Triple("get_window_state", "som", false),
                ),
                recorded,
            )

            val axRecorded = mutableListOf<Triple<String, String, Boolean>>()
            val axExec =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"click","element":1,"mode":"ax","delivery_mode":"foreground"}""",
                        { true },
                    ) {
                        axRecorded += Triple(it.name, it.mode, it.isPreRead)
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(axExec.run(preAx).getString("output").contains("isError"))
            assertEquals(listOf(Triple("get_window_state", "ax", true)), axRecorded)

            assertEquals("som", resolvePreReadMode("som"))
            assertEquals("ax", resolvePreReadMode("ax"))
            assertEquals("vision", resolvePreReadMode("vision"))
            assertNull(
                phoneComputerExecution(
                    """{"action":"click","element":1,"mode":"vision","delivery_mode":"foreground"}""",
                    { true },
                ) { JSONObject().put("ok", true) },
            )
            assertNull(
                phoneComputerExecution(
                    """{"action":"run_steps","mode":"vision","steps":[{"action":"click","element":1,"delivery_mode":"foreground"}]}""",
                    { true },
                ) { JSONObject().put("ok", true) },
            )
            assertNotNull(
                phoneComputerExecution(
                    """{"action":"click","coordinate":[100,200],"mode":"vision","capture_after":true}""",
                    { true },
                ) { JSONObject().put("ok", true) },
            )

            assertTrue(shouldCaptureVisualSafetyPixels("som", canCapture = true))
            assertFalse(shouldIncludeWireScreenshot("som", includeScreenshotArg = false))
            assertTrue(shouldIncludeWireScreenshot("som", includeScreenshotArg = true))
            assertFalse(shouldCaptureVisualSafetyPixels("ax", canCapture = true))
            assertFalse(shouldIncludeWireScreenshot("ax", includeScreenshotArg = true))
            assertFalse(shouldCaptureVisualSafetyPixels("som", canCapture = false))

            val rowA = PhoneElement("0.1", PhoneRole.Button, "Item 1", "10 100 300 160")
            val rowB = PhoneElement("0.1", PhoneRole.Button, "Item 1", "10 40 300 100")
            val clockA = PhoneElement("0.2", PhoneRole.Button, "12:00", "10 10 120 30")
            val clockB = PhoneElement("0.2", PhoneRole.Button, "12:01", "10 10 120 30")
            val container = GuideVisualBox(0, 50, 400, 500)
            val frameA = PhoneFrame(1, 0, 0, listOf(rowA, clockA), packageName = "com.example.app")
            val frameClockTick = PhoneFrame(1, 0, 0, listOf(rowA, clockB), packageName = "com.example.app")
            val frameMoved = PhoneFrame(1, 0, 0, listOf(rowB, clockA), packageName = "com.example.app")
            val nextContainer = GuideVisualBox(0, 30, 400, 500)
            val shiftedRow = PhoneElement("0.1", PhoneRole.Button, "Item 1", "10 35 300 45")
            val frameShifted = PhoneFrame(1, 0, 0, listOf(shiftedRow), packageName = "com.example.app")
            assertEquals(
                ScrollProgressVerdict.NoProgress,
                evaluateScrollProgress(frameA, frameA, PhoneStep.Forward, container),
            )
            assertEquals(
                ScrollProgressVerdict.NoProgress,
                evaluateScrollProgress(frameA, frameClockTick, PhoneStep.Forward, container),
            )
            assertEquals(
                ScrollProgressVerdict.Confirmed,
                evaluateScrollProgress(frameA, frameMoved, PhoneStep.Forward, container),
            )
            assertEquals(
                ScrollProgressVerdict.Confirmed,
                evaluateScrollProgress(frameA, frameShifted, PhoneStep.Forward, container, nextContainer),
            )

            assertNull(
                phoneComputerExecution(
                    """{"action":"set_value","element":1,"value":"hi","delivery_mode":"foreground"}""",
                    { true },
                ) { error("must reject standalone set_value with delivery_mode") },
            )
            val view = PhoneComputerView(frameA, pid = 3)
            assertNull(view.locate(1L, null))
            assertNull(view.locate(1L, "wrong-token"))
            assertSame(rowA, view.locate(1L, view.elementToken(1)))
            val noPixelsEl = view.encode("Title", png = null, mode = "som").getJSONArray("elements").getJSONObject(0)
            assertTrue(noPixelsEl.has("frame"))
            assertFalse(noPixelsEl.has("screenshot_frame"))

            val pixels = PhonePixels(GuideVisualBox(0, 0, 400, 500), 400, 500, "d", emptyList())
            val pixelView = PhoneComputerView(frameA, pid = 3, pixels = pixels)
            val noPngJson = pixelView.encode("Title", png = null, mode = "som")
            val noPngEl = noPngJson.getJSONArray("elements").getJSONObject(0)
            assertTrue(noPngEl.has("frame"))
            assertFalse(noPngEl.has("screenshot_frame"))
            assertTrue(noPngJson.has("screenshot_width"))
            assertTrue(noPngJson.has("screenshot_height"))
            assertFalse(noPngJson.has("screenshot_png_b64"))
            val withPngEl = pixelView.encode("Title", png = "abc", mode = "som").getJSONArray("elements").getJSONObject(0)
            assertTrue(withPngEl.has("screenshot_frame"))

            val singleSealExec =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"click","element":1,"delivery_mode":"foreground"}""",
                        { true },
                    ) { JSONObject().put("ok", true) },
                )
            val wrongClick =
                script(
                    "click",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,""" +
                        """"element_index":2,"button":"left","delivery_mode":"foreground"}""",
                )
            assertFalse(singleSealExec.run(preAx).getString("output").contains("isError"))
            assertTrue(singleSealExec.run(wrongClick).getString("output").contains("isError"))
            assertTrue(singleSealExec.run(fgClick).getString("output").contains("isError"))

            val prevLocale = Locale.getDefault()
            try {
                Locale.setDefault(Locale.forLanguageTag("tr-TR"))
                val scrollExec =
                    requireNotNull(
                        phoneComputerExecution(
                            """{"action":"scroll","element":1,"direction":"RIGHT","delivery_mode":"foreground"}""",
                            { true },
                        ) { JSONObject().put("ok", true) },
                    )
                val scrollCall =
                    script(
                        "scroll",
                        """{"session":"hermes-0123456789ab","window_id":2,"pid":3,""" +
                            """"element_index":1,"direction":"right","delivery_mode":"foreground"}""",
                    )
                assertFalse(scrollExec.run(preAx).getString("output").contains("isError"))
                assertFalse(scrollExec.run(scrollCall).getString("output").contains("isError"))
            } finally {
                Locale.setDefault(prevLocale)
            }

            assertNull(
                phoneComputerExecution(
                    """{"action":"run_steps","delivery_mode":"foreground","steps":[""" +
                        """{"action":"set_value","element":1,"value":"hi"},""" +
                        """{"action":"click","element":1}]}""",
                    { true },
                ) { error("second step must not use element index") },
            )
            val batchRequests = mutableListOf<Pair<String, JSONObject>>()
            val batchExec =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","delivery_mode":"foreground","steps":[""" +
                            """{"action":"set_value","element":1,"value":"hi"},""" +
                            """{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        batchRequests += it.name to it.request
                        JSONObject().put("ok", true)
                    },
                )
            val setCall =
                script(
                    "set_value",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"element_index":1,"value":"hi"}""",
                )
            val typeFg = script("type_text", """{"session":"hermes-0123456789ab","text":"hi","delivery_mode":"foreground"}""")
            assertFalse(batchExec.run(preAx).getString("output").contains("isError"))
            assertFalse(batchExec.run(setCall).getString("output").contains("isError"))
            assertFalse(batchExec.run(typeFg).getString("output").contains("isError"))
            val setReq = batchRequests.single { it.first == "set_value" }.second
            val typeReq = batchRequests.single { it.first == "type_text" }.second
            assertFalse(setReq.has("delivery_mode"))
            assertEquals("foreground", typeReq.optString("delivery_mode"))
        }

    @Test
    fun computerFailureIncludesTreeMarkdownForErrors() {
        val noWindow = computerFailure("no_window", "No permitted foreground window is available.")
        assertTrue(noWindow.getBoolean("isError"))
        assertFalse(noWindow.getBoolean("ok"))
        assertEquals("no_window", noWindow.getString("code"))
        assertEquals("No permitted foreground window is available.", noWindow.getString("message"))
        assertEquals("no_window: No permitted foreground window is available.", noWindow.getString("tree_markdown"))

        val detailed = computerFailure("paused_by_user", "Paused.", detailCode = "paused_by_user (manual)")
        assertEquals("paused_by_user (manual): Paused.", detailed.getString("tree_markdown"))
    }

    @Test
    fun phoneComputerExecutionPreservesTreeMarkdownForRefusedAndHandlerErrors() =
        runBlocking {
            val driver =
                requireNotNull(
                    phoneComputerExecution("""{"action":"capture","mode":"ax"}""", { true }) {
                        pausedByUserFailure(GuidePauseReason.Manual)
                    },
                )
            val refused = driver.run("other")
            assertEquals(1, refused.getInt("exit_code"))
            val refusedJson = JSONObject(refused.getString("output"))
            assertEquals("unavailable", refusedJson.getString("code"))
            assertEquals("unavailable: This phone cannot perform this request.", refusedJson.getString("tree_markdown"))

            val handlerError = driver.run(get)
            assertEquals(0, handlerError.getInt("exit_code"))
            val handlerJson = JSONObject(handlerError.getString("output"))
            assertEquals("paused_by_user", handlerJson.getString("code"))
            assertEquals("manual", handlerJson.getString("reason"))
            assertEquals(
                "paused_by_user (manual): Phone control is paused. Only the user can resume it on the phone; tools cannot resume it.",
                handlerJson.getString("tree_markdown"),
            )
        }

    @Test
    fun notifyTurnEndedForwardsOnlyWhileRegisteredAndAccessCurrent() {
        val events = mutableListOf<Triple<String?, PhoneCallScope?, Long>>()
        val grants = PhoneProfileGrants()
        grants.retain(listOf("iris"))
        val activeAccess = grants.capture("iris")
        val scope = PhoneCallScope("session-1", "epoch-1", NativeAdmission("run-1", 1))
        val first =
            PhoneComputerAccess(
                owner = "account",
                profile = "iris",
                deviceId = "phone",
                access = activeAccess,
                onTurnEnded = { sid, completed, bridgeId -> events += Triple(sid, completed, bridgeId) },
                handle = { _, _, _, _ -> JSONObject().put("ok", true) },
            )
        val replacement =
            PhoneComputerAccess(
                owner = "account",
                profile = "iris",
                deviceId = "phone-2",
                access = PhoneProfileAccess(),
                handle = { _, _, _, _ -> JSONObject().put("ok", true) },
            )
        val revocable =
            PhoneComputerAccess(
                owner = "account",
                profile = "iris",
                deviceId = "phone-3",
                access = activeAccess,
                onTurnEnded = { sid, completed, bridgeId -> events += Triple(sid, completed, bridgeId) },
                handle = { _, _, _, _ -> JSONObject().put("ok", true) },
            )
        try {
            // Ignored before register().
            first.notifyTurnEnded("session-1", scope, 7L)
            assertTrue(events.isEmpty())

            first.register()
            first.notifyTurnEnded("session-1", scope, 7L)
            first.notifyTurnEnded(null, null, 9L)
            assertEquals(listOf(Triple("session-1", scope, 7L), Triple(null, null, 9L)), events)

            first.close()
            first.notifyTurnEnded("session-2", scope, 11L)
            assertEquals(2, events.size)

            replacement.register()
            first.notifyTurnEnded("session-3", scope, 13L)
            assertEquals(2, events.size)
            replacement.close()

            // Ignored once profile access is revoked even if still assigned to current.
            revocable.register()
            grants.retain(emptyList())
            revocable.notifyTurnEnded("session-4", scope, 15L)
            assertEquals(2, events.size)
        } finally {
            first.close()
            replacement.close()
            revocable.close()
        }
    }

    @Test
    fun notifyBridgeReplacedForwardsOnlyWhileRegisteredAndAccessCurrent() {
        val swaps = mutableListOf<Pair<Long, Long>>()
        val grants = PhoneProfileGrants()
        grants.retain(listOf("iris"))
        val activeAccess = grants.capture("iris")
        val first =
            PhoneComputerAccess(
                owner = "account",
                profile = "iris",
                deviceId = "phone",
                access = activeAccess,
                onBridgeReplaced = { oldId, newId -> swaps += oldId to newId },
                handle = { _, _, _, _ -> JSONObject().put("ok", true) },
            )
        val replacement =
            PhoneComputerAccess(
                owner = "account",
                profile = "iris",
                deviceId = "phone-2",
                access = PhoneProfileAccess(),
                handle = { _, _, _, _ -> JSONObject().put("ok", true) },
            )
        val revocable =
            PhoneComputerAccess(
                owner = "account",
                profile = "iris",
                deviceId = "phone-3",
                access = activeAccess,
                onBridgeReplaced = { oldId, newId -> swaps += oldId to newId },
                handle = { _, _, _, _ -> JSONObject().put("ok", true) },
            )
        try {
            // Ignored before register().
            first.notifyBridgeReplaced(1L, 2L)
            assertTrue(swaps.isEmpty())

            first.register()
            first.notifyBridgeReplaced(1L, 2L)
            assertEquals(listOf(1L to 2L), swaps)

            first.close()
            first.notifyBridgeReplaced(2L, 3L)
            assertEquals(1, swaps.size)

            replacement.register()
            first.notifyBridgeReplaced(3L, 4L)
            assertEquals(1, swaps.size)
            replacement.close()

            // Ignored once profile access is revoked even if still assigned to current.
            revocable.register()
            grants.retain(emptyList())
            revocable.notifyBridgeReplaced(4L, 5L)
            assertEquals(1, swaps.size)
        } finally {
            first.close()
            replacement.close()
            revocable.close()
        }
    }

    @Test
    fun focusAppRaiseWindowAndSessionlessBringToFrontMatchV112() =
        runBlocking {
            val listWindows = script("list_windows", """{"session":"hermes-0123456789ab"}""")
            val listWindowsNoSession = script("list_windows", """{"on_screen_only":true}""")
            val bringNoSession = script("bring_to_front", """{"pid":3,"window_id":2}""")
            val bringSameSession = script("bring_to_front", """{"session":"hermes-0123456789ab","pid":3,"window_id":2}""")
            val bringOtherSession = script("bring_to_front", """{"session":"hermes-fedcba987654","pid":3,"window_id":2}""")
            val bringNullSession = script("bring_to_front", """{"session":null,"pid":3,"window_id":2}""")

            // 1. focus_app(raise_window=true) -> list_windows -> sessionless bring_to_front succeeds once; 2nd is refused.
            val raiseSeen = mutableListOf<String>()
            val raiseExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"focus_app","app":"Chrome","raise_window":true}""", { true }) {
                        raiseSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(raiseExec.run(listWindows).getString("output").contains("isError"))
            assertFalse(raiseExec.run(bringNoSession).getString("output").contains("isError"))
            assertTrue(raiseExec.run(bringNoSession).getString("output").contains("isError"))
            assertEquals(listOf("list_windows", "bring_to_front"), raiseSeen)

            // Legacy focus_app(bring_to_front=true) also accepts sessionless bring_to_front.
            val legacySeen = mutableListOf<String>()
            val legacyExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"focus_app","app":"Chrome","bring_to_front":true}""", { true }) {
                        legacySeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(legacyExec.run(listWindows).getString("output").contains("isError"))
            assertFalse(legacyExec.run(bringNoSession).getString("output").contains("isError"))
            assertEquals(listOf("list_windows", "bring_to_front"), legacySeen)

            // 2. bring_to_front with matching session succeeds; mismatched or null session is refused.
            val matchSeen = mutableListOf<String>()
            val matchExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"focus_app","app":"Chrome","raise_window":true}""", { true }) {
                        matchSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(matchExec.run(listWindows).getString("output").contains("isError"))
            assertTrue(matchExec.run(bringOtherSession).getString("output").contains("isError"))
            assertTrue(matchExec.run(bringNullSession).getString("output").contains("isError"))
            assertFalse(matchExec.run(bringSameSession).getString("output").contains("isError"))
            assertEquals(listOf("list_windows", "bring_to_front"), matchSeen)

            // 3. focus_app(raise_window=false), omitted raise_window, and explicit raise_window=false
            // overriding bring_to_front=true refuse bring_to_front (pure focus never raises foreground).
            for (spec in listOf(
                """{"action":"focus_app","app":"Chrome","raise_window":false}""",
                """{"action":"focus_app","app":"Chrome"}""",
                """{"action":"focus_app","app":"Chrome","raise_window":false,"bring_to_front":true}""",
            )) {
                val seen = mutableListOf<String>()
                val exec =
                    requireNotNull(
                        phoneComputerExecution(spec, { true }) {
                            seen += it.name
                            JSONObject().put("ok", true)
                        },
                    )
                assertFalse(spec, exec.run(listWindows).getString("output").contains("isError"))
                assertTrue(spec, exec.run(bringNoSession).getString("output").contains("isError"))
                assertEquals(spec, listOf("list_windows"), seen)
            }

            // 4. focus_app(raise_window=true) allows a 2nd list_windows CLI refetch and refuses a 3rd.
            val refetchSeen = mutableListOf<String>()
            val refetchExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"focus_app","app":"Chrome","raise_window":true}""", { true }) {
                        refetchSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(refetchExec.run(listWindows).getString("output").contains("isError"))
            assertFalse(refetchExec.run(listWindows).getString("output").contains("isError"))
            assertTrue(refetchExec.run(listWindows).getString("output").contains("isError"))
            assertFalse(refetchExec.run(bringNoSession).getString("output").contains("isError"))
            assertEquals(listOf("list_windows", "list_windows", "bring_to_front"), refetchSeen)

            // 5. Foreground click with bring_to_front=true allows one sessionless bring_to_front before click; 2nd is refused.
            val fgClick =
                script(
                    "click",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,""" +
                        """"element_index":1,"button":"left","delivery_mode":"foreground"}""",
                )
            val fgSeen = mutableListOf<String>()
            val fgExec =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"click","element":1,"delivery_mode":"foreground","bring_to_front":true}""",
                        { true },
                    ) {
                        fgSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(fgExec.run(bringNoSession).getString("output").contains("isError"))
            assertTrue(fgExec.run(bringNoSession).getString("output").contains("isError"))
            assertFalse(fgExec.run(fgClick).getString("output").contains("isError"))
            assertTrue(fgExec.run(bringNoSession).getString("output").contains("isError"))
            assertEquals(listOf("bring_to_front", "click"), fgSeen)

            // Failed bring_to_front before foreground click seals subsequent writes.
            val failedFgSeen = mutableListOf<String>()
            val failedFgExec =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"click","element":1,"delivery_mode":"foreground","bring_to_front":true}""",
                        { true },
                    ) {
                        failedFgSeen += it.name
                        computerFailure("unavailable", "focus failed")
                    },
                )
            assertTrue(failedFgExec.run(bringNoSession).getString("output").contains("isError"))
            assertTrue(failedFgExec.run(fgClick).getString("output").contains("isError"))
            assertEquals(listOf("bring_to_front"), failedFgSeen)

            // Case 2 bring_to_front after a pre-read is refused and seals subsequent click.
            val afterPreReadSeen = mutableListOf<String>()
            val afterPreReadExec =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"click","element":1,"delivery_mode":"foreground","bring_to_front":true}""",
                        { true },
                    ) {
                        afterPreReadSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(afterPreReadExec.run(get).getString("output").contains("isError"))
            assertTrue(afterPreReadExec.run(bringNoSession).getString("output").contains("isError"))
            assertTrue(afterPreReadExec.run(fgClick).getString("output").contains("isError"))
            assertEquals(listOf("get_window_state"), afterPreReadSeen)

            // requestsRaiseWindow precedence: explicit raise_window overrides legacy bring_to_front.
            assertTrue(requestsRaiseWindow(JSONObject("""{"action":"focus_app","raise_window":true,"bring_to_front":false}""")))
            assertFalse(requestsRaiseWindow(JSONObject("""{"action":"focus_app","raise_window":false,"bring_to_front":true}""")))
            assertTrue(requestsRaiseWindow(JSONObject("""{"action":"focus_app","bring_to_front":true}""")))
            assertFalse(requestsRaiseWindow(JSONObject("""{"action":"focus_app"}""")))

            // Background click with bring_to_front=true still refuses bring_to_front.
            val bgSeen = mutableListOf<String>()
            val bgExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":1,"bring_to_front":true}""", { true }) {
                        bgSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertTrue(bgExec.run(bringNoSession).getString("output").contains("isError"))
            assertTrue(bgSeen.isEmpty())

            // 6. Non-bring_to_front calls without session are still refused.
            val clickNoSession =
                script("click", """{"window_id":2,"pid":3,"element_index":1,"button":"left"}""")
            val clickSeen = mutableListOf<String>()
            val clickExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":1}""", { true }) {
                        clickSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertTrue(clickExec.run(clickNoSession).getString("output").contains("isError"))
            assertTrue(clickSeen.isEmpty())
            val listSeen = mutableListOf<String>()
            val listExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"list_windows"}""", { true }) {
                        listSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertTrue(listExec.run(listWindowsNoSession).getString("output").contains("isError"))
            assertTrue(listSeen.isEmpty())

            // 7. Invalid non-boolean raise_window or raise_window on non-focus_app actions is rejected.
            for (bad in listOf(
                """{"action":"focus_app","app":"Chrome","raise_window":"true"}""",
                """{"action":"focus_app","app":"Chrome","raise_window":1}""",
                """{"action":"focus_app","app":"Chrome","raise_window":null}""",
                """{"action":"click","element":1,"raise_window":true}""",
                """{"action":"click","element":1,"raise_window":false}""",
                """{"action":"run_steps","raise_window":true,"steps":[{"action":"click","element":1}]}""",
                """{"action":"run_steps","steps":[{"action":"click","element":1,"raise_window":true}]}""",
            )) {
                assertNull("Expected rejected: $bad", phoneComputerExecution(bad, { true }) { JSONObject() })
            }

            // 8. focus_app(raise_window=true) rejects unexpected tools and mismatched args while keeping valid calls working.
            val strictSeen = mutableListOf<String>()
            val strictExec =
                requireNotNull(
                    phoneComputerExecution("""{"action":"focus_app","app":"Chrome","raise_window":true}""", { true }) {
                        strictSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            val unexpectedClick =
                script(
                    "click",
                    """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"element_index":1,"button":"left"}""",
                )
            val unlistedTool = script("unknown_tool", """{"session":"hermes-0123456789ab"}""")
            assertTrue(strictExec.run(listWindowsNoSession).getString("output").contains("isError"))
            assertTrue(strictExec.run(unexpectedClick).getString("output").contains("isError"))
            assertTrue(strictExec.run(unlistedTool).getString("output").contains("isError"))
            assertTrue(strictExec.run(bringOtherSession).getString("output").contains("isError"))
            assertTrue(strictExec.run(bringNullSession).getString("output").contains("isError"))
            assertFalse(strictExec.run(listWindows).getString("output").contains("isError"))
            assertFalse(strictExec.run(bringNoSession).getString("output").contains("isError"))
            assertEquals(listOf("list_windows", "bring_to_front"), strictSeen)
        }

    @Test
    fun resolveScrollStepsDistinguishesHorizontalDirectionalAndLegacyActions() {
        val actionForward = 0x00001000
        val actionBackward = 0x00002000
        val actionUp = 0x01020038
        val actionLeft = 0x01020039
        val actionDown = 0x0102003a
        val actionRight = 0x0102003b

        fun resolve(vararg ids: Int): Set<PhoneStep> =
            resolveScrollSteps(
                actions = ids.toSet(),
                scrollDownId = actionDown,
                scrollUpId = actionUp,
                scrollLeftId = actionLeft,
                scrollRightId = actionRight,
                scrollForwardId = actionForward,
                scrollBackwardId = actionBackward,
            )

        assertEquals(setOf(PhoneStep.ScrollRight), resolve(actionForward, actionRight))
        assertEquals(
            setOf(PhoneStep.ScrollLeft, PhoneStep.ScrollRight),
            resolve(actionForward, actionBackward, actionLeft, actionRight),
        )
        assertEquals(
            setOf(PhoneStep.Forward, PhoneStep.Backward),
            resolve(actionDown, actionUp, actionForward),
        )
        assertEquals(
            setOf(PhoneStep.Forward),
            resolve(actionDown, actionForward),
        )
        assertEquals(
            setOf(PhoneStep.Forward, PhoneStep.Backward),
            resolve(actionForward, actionBackward),
        )
        assertEquals(emptySet<PhoneStep>(), resolve())
    }

    @Test
    fun shouldRetryEmptyAxCaptureSkipsSensitiveAndNonEmptyFrames() {
        val emptyClear = PhoneFrame(1, 0, 0, emptyList(), packageName = "com.example.app")
        val emptyRedacted =
            emptyClear.copy(redactedBoxes = listOf(GuideVisualBox(0, 0, 100, 100)))
        val emptyEditable = emptyClear.copy(hasVisibleEditable = true)
        val nonEmpty =
            emptyClear.copy(elements = listOf(PhoneElement("0.1", PhoneRole.Button, "Open", "0 0 100 80")))

        assertTrue(shouldRetryEmptyAxCapture(emptyClear))
        assertFalse(shouldRetryEmptyAxCapture(emptyRedacted))
        assertFalse(shouldRetryEmptyAxCapture(emptyEditable))
        assertFalse(shouldRetryEmptyAxCapture(nonEmpty))
    }

    @Test
    fun rankDefaultScrollTargetsPrefersSubstantialContainersInOrderAndUsesAxisSpan() {
        val innerList =
            PhoneElement(
                path = "0.1",
                role = PhoneRole.Scroll,
                label = "Inner",
                bounds = "0 100 714 1271",
                steps = setOf(PhoneStep.Forward, PhoneStep.Backward),
            )
        val outerList =
            PhoneElement(
                path = "0.2",
                role = PhoneRole.Scroll,
                label = "Outer",
                bounds = "0 0 714 1456",
                steps = setOf(PhoneStep.Forward, PhoneStep.Backward),
            )
        assertEquals(
            listOf(innerList, outerList),
            rankDefaultScrollTargets(listOf(innerList, outerList), PhoneStep.Forward),
        )

        val tinyStrip =
            PhoneElement(
                path = "0.0",
                role = PhoneRole.Scroll,
                label = "Strip",
                bounds = "0 0 714 69",
                steps = setOf(PhoneStep.Forward, PhoneStep.Backward),
            )
        assertEquals(
            listOf(innerList, tinyStrip),
            rankDefaultScrollTargets(listOf(tinyStrip, innerList), PhoneStep.Forward),
        )

        val narrowHorizontal =
            PhoneElement(
                path = "0.3",
                role = PhoneRole.Scroll,
                label = "Narrow",
                bounds = "0 0 120 800",
                steps = setOf(PhoneStep.ScrollRight),
            )
        val wideHorizontal =
            PhoneElement(
                path = "0.4",
                role = PhoneRole.Scroll,
                label = "Wide",
                bounds = "0 0 700 200",
                steps = setOf(PhoneStep.ScrollRight),
            )
        assertEquals(
            listOf(wideHorizontal, narrowHorizontal),
            rankDefaultScrollTargets(listOf(narrowHorizontal, wideHorizontal, innerList), PhoneStep.ScrollRight),
        )
    }

    @Test
    fun executeAxScrollSingleTargetReceiptsAndInterruptions() =
        runBlocking {
            val primary =
                PhoneElement(
                    path = "0.1",
                    role = PhoneRole.Scroll,
                    label = "Primary",
                    bounds = "0 100 500 900",
                    steps = setOf(PhoneStep.Forward, PhoneStep.Backward),
                )
            val secondary =
                PhoneElement(
                    path = "0.2",
                    role = PhoneRole.Scroll,
                    label = "Secondary",
                    bounds = "520 100 1080 900",
                    steps = setOf(PhoneStep.Forward, PhoneStep.Backward),
                )

            fun frameWith(
                top: Int,
                window: Int = 1,
                primarySteps: Set<PhoneStep> = setOf(PhoneStep.Forward, PhoneStep.Backward),
            ): PhoneFrame =
                PhoneFrame(
                    window = window,
                    display = 0,
                    rotation = 0,
                    elements =
                        listOf(
                            primary.copy(steps = primarySteps),
                            secondary,
                            PhoneElement(
                                path = "0.1.0",
                                role = PhoneRole.Button,
                                label = "Row 1",
                                bounds = "20 $top 480 ${top + 100}",
                            ),
                        ),
                    packageName = "com.example.feed",
                )

            fun ok(): JSONObject = JSONObject().put("ok", true)

            fun pausedErr(): JSONObject = computerFailure("paused_by_user", "Paused.")

            fun staleErr(): JSONObject = computerFailure("stale_element", "Stale.")

            fun restrictedErr(): JSONObject = computerFailure("not_allowed", "Restricted.")

            // 1. amount = 1 with visible movement reports steps_executed=1 and no_progress_observed absent/false.
            val f0 = frameWith(150)
            val f1 = frameWith(110)
            val f2 = frameWith(70)
            val f3 = frameWith(30)
            val oneMovedTargets = mutableListOf<String>()
            var oneMovedSettles = 0
            val oneMoved =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 1,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { f1 },
                    submitStep = { _, t ->
                        oneMovedTargets += t.path
                        ok()
                    },
                    settle = { oneMovedSettles++ },
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(listOf("0.1"), oneMovedTargets)
            assertEquals(1, oneMovedSettles)
            assertTrue(oneMoved.getBoolean("ok"))
            assertEquals("confirmed", oneMoved.getString("effect"))
            assertTrue(oneMoved.getBoolean("verified"))
            assertEquals(1, oneMoved.getInt("steps_executed"))
            assertFalse(oneMoved.optBoolean("no_progress_observed", false))

            // 2. amount = 1 with no movement on a multi-region frame never touches the 2nd container.
            val selectedDefault = rankDefaultScrollTargets(f0.elements, PhoneStep.Forward).first()
            assertEquals("0.1", selectedDefault.path)
            val oneStuckTargets = mutableListOf<String>()
            val oneStuck =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = selectedDefault,
                    step = PhoneStep.Forward,
                    amount = 1,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { f0 },
                    submitStep = { _, t ->
                        oneStuckTargets += t.path
                        ok()
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(listOf("0.1"), oneStuckTargets)
            assertTrue(oneStuck.getBoolean("ok"))
            assertEquals("suspected_noop", oneStuck.getString("effect"))
            assertFalse(oneStuck.getBoolean("verified"))
            assertEquals(1, oneStuck.getInt("steps_executed"))
            assertTrue(oneStuck.getBoolean("no_progress_observed"))

            // 3. amount = 3 with movement across all 3 steps executes 3 times without no_progress_observed.
            val threeFrames = ArrayDeque(listOf(f1, f2, f3))
            val threeMovedTargets = mutableListOf<String>()
            var threeMovedSettles = 0
            val threeMoved =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 3,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { threeFrames.removeFirst() },
                    submitStep = { _, t ->
                        threeMovedTargets += t.path
                        ok()
                    },
                    settle = { threeMovedSettles++ },
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(listOf("0.1", "0.1", "0.1"), threeMovedTargets)
            assertEquals(3, threeMovedSettles)
            assertTrue(threeMoved.getBoolean("ok"))
            assertEquals("confirmed", threeMoved.getString("effect"))
            assertTrue(threeMoved.getBoolean("verified"))
            assertEquals(3, threeMoved.getInt("steps_executed"))
            assertFalse(threeMoved.optBoolean("no_progress_observed", false))

            // 4. amount = 3 with multi-region no-progress after step 1 stops before step 2 and never switches container.
            val threeStuckTargets = mutableListOf<String>()
            val threeStuck =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = rankDefaultScrollTargets(f0.elements, PhoneStep.Forward).first(),
                    step = PhoneStep.Forward,
                    amount = 3,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { f0 },
                    submitStep = { _, t ->
                        threeStuckTargets += t.path
                        ok()
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(listOf("0.1"), threeStuckTargets)
            assertTrue(threeStuck.getBoolean("ok"))
            assertEquals("suspected_noop", threeStuck.getString("effect"))
            assertFalse(threeStuck.getBoolean("verified"))
            assertEquals(1, threeStuck.getInt("steps_executed"))
            assertTrue(threeStuck.getBoolean("no_progress_observed"))

            // 5. step 1 stale_element preserves stale_element (0 sent); step 2 stale converts to scroll_outcome_unverifiable.
            val step1Err =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 3,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { f1 },
                    submitStep = { _, _ -> staleErr() },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertTrue(step1Err.getBoolean("isError"))
            assertEquals("stale_element", step1Err.getString("code"))
            assertFalse(step1Err.has("steps_executed"))

            var step2ErrAttempts = 0
            val step2Err =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 3,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { f1 },
                    submitStep = { _, _ ->
                        step2ErrAttempts++
                        if (step2ErrAttempts == 2) staleErr() else ok()
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(2, step2ErrAttempts)
            assertTrue(step2Err.getBoolean("isError"))
            assertEquals("scroll_outcome_unverifiable", step2Err.getString("code"))
            assertEquals("unverifiable", step2Err.getString("effect"))
            assertFalse(step2Err.getBoolean("verified"))
            assertEquals(1, step2Err.getInt("steps_executed"))

            // 6. amount = 3 interrupted after step 1 by pause, revoke, or window change never emits step 2.
            var pausedAfterOne = false
            var pausedAttempts = 0
            val pausedResult =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 3,
                    isPaused = { pausedAfterOne },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { f1 },
                    submitStep = { _, _ ->
                        pausedAttempts++
                        pausedAfterOne = true
                        ok()
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(1, pausedAttempts)
            assertTrue(pausedResult.getBoolean("isError"))
            assertEquals("paused_by_user", pausedResult.getString("code"))
            assertEquals("unverifiable", pausedResult.getString("effect"))
            assertFalse(pausedResult.getBoolean("verified"))
            assertEquals(1, pausedResult.getInt("steps_executed"))

            var permittedAfterOne = true
            var revokedAttempts = 0
            val revokedResult =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 3,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { permittedAfterOne },
                    readFrame = { f1 },
                    submitStep = { _, _ ->
                        revokedAttempts++
                        permittedAfterOne = false
                        ok()
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(1, revokedAttempts)
            assertTrue(revokedResult.getBoolean("isError"))
            assertEquals("not_allowed", revokedResult.getString("code"))
            assertEquals("unverifiable", revokedResult.getString("effect"))
            assertFalse(revokedResult.getBoolean("verified"))
            assertEquals(1, revokedResult.getInt("steps_executed"))

            var changedWindowAttempts = 0
            val changedWindowResult =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 3,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { frameWith(110, window = 2) },
                    submitStep = { _, _ ->
                        changedWindowAttempts++
                        ok()
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals(1, changedWindowAttempts)
            assertTrue(changedWindowResult.getBoolean("isError"))
            assertEquals("scroll_outcome_unverifiable", changedWindowResult.getString("code"))
            assertEquals("unverifiable", changedWindowResult.getString("effect"))
            assertFalse(changedWindowResult.getBoolean("verified"))
            assertEquals(1, changedWindowResult.getInt("steps_executed"))

            // 7. ReachedEdge (both i > 0 and post-final) distinguishes confirmed vs suspected_noop.
            for (reps in listOf(1, 3)) {
                val movedEdge =
                    executeAxScroll(
                        initialFrame = f0,
                        initialTarget = primary,
                        step = PhoneStep.Forward,
                        amount = reps,
                        isPaused = { false },
                        isLive = { true },
                        isPermitted = { true },
                        readFrame = { frameWith(110, primarySteps = setOf(PhoneStep.Backward)) },
                        submitStep = { _, _ -> ok() },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        acceptedResult = ::ok,
                    )
                assertTrue(movedEdge.getBoolean("reached_edge"))
                assertEquals("confirmed", movedEdge.getString("effect"))
                assertTrue(movedEdge.getBoolean("verified"))
                assertEquals(1, movedEdge.getInt("steps_executed"))
                assertFalse(movedEdge.optBoolean("no_progress_observed", false))

                val unmovedEdge =
                    executeAxScroll(
                        initialFrame = f0,
                        initialTarget = primary,
                        step = PhoneStep.Forward,
                        amount = reps,
                        isPaused = { false },
                        isLive = { true },
                        isPermitted = { true },
                        readFrame = { frameWith(150, primarySteps = setOf(PhoneStep.Backward)) },
                        submitStep = { _, _ -> ok() },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        acceptedResult = ::ok,
                    )
                assertTrue(unmovedEdge.getBoolean("reached_edge"))
                assertEquals("suspected_noop", unmovedEdge.getString("effect"))
                assertFalse(unmovedEdge.getBoolean("verified"))
                assertEquals(1, unmovedEdge.getInt("steps_executed"))
                assertTrue(unmovedEdge.getBoolean("no_progress_observed"))
            }

            // 8. Post-final null or changed window returns scroll_outcome_unverifiable (never accepted/stale_element).
            for (afterFrame in listOf(null, frameWith(110, window = 2))) {
                val finalChanged =
                    executeAxScroll(
                        initialFrame = f0,
                        initialTarget = primary,
                        step = PhoneStep.Forward,
                        amount = 1,
                        isPaused = { false },
                        isLive = { true },
                        isPermitted = { true },
                        readFrame = { afterFrame },
                        submitStep = { _, _ -> ok() },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        acceptedResult = ::ok,
                    )
                assertTrue(finalChanged.getBoolean("isError"))
                assertEquals("scroll_outcome_unverifiable", finalChanged.getString("code"))
                assertEquals("unverifiable", finalChanged.getString("effect"))
                assertFalse(finalChanged.getBoolean("verified"))
                assertEquals(1, finalChanged.getInt("steps_executed"))
            }

            val finalTargetMissing =
                executeAxScroll(
                    initialFrame = f0,
                    initialTarget = primary,
                    step = PhoneStep.Forward,
                    amount = 1,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { f0.copy(elements = listOf(secondary)) },
                    submitStep = { _, _ -> ok() },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertTrue(finalTargetMissing.getBoolean("isError"))
            assertEquals("scroll_outcome_unverifiable", finalTargetMissing.getString("code"))
            assertEquals("unverifiable", finalTargetMissing.getString("effect"))
            assertEquals(1, finalTargetMissing.getInt("steps_executed"))
        }

    @Test
    fun decideNoAxScrollFallbackRejectsHomeTruncatedAndScrollContainersAndDetectsEdges() {
        val launcherPkg = "com.google.android.apps.nexuslauncher"
        val homePackages = setOf(launcherPkg)

        fun frame(
            pkg: String,
            elements: List<PhoneElement>,
            truncated: Boolean = false,
        ) = PhoneFrame(
            window = 1,
            display = 0,
            rotation = 0,
            elements = elements,
            packageName = pkg,
            truncated = truncated,
        )

        val button =
            PhoneElement(path = "0.0", role = PhoneRole.Button, label = "Open", bounds = "10 10 200 100")

        // Home launcher never blind-swipes (even if only opposite-direction step is exposed).
        assertEquals(
            NoAxScrollFallback.NoTarget,
            decideNoAxScrollFallback(frame(launcherPkg, listOf(button)), PhoneStep.Backward, homePackages),
        )
        assertEquals(
            NoAxScrollFallback.NoTarget,
            decideNoAxScrollFallback(frame(launcherPkg, listOf(button)), PhoneStep.Forward, homePackages),
        )

        val horizOnly =
            PhoneElement(
                path = "0.1",
                role = PhoneRole.Scroll,
                label = "Pages",
                bounds = "0 0 1080 1800",
                steps = setOf(PhoneStep.ScrollLeft, PhoneStep.ScrollRight),
            )
        assertEquals(
            NoAxScrollFallback.NoTarget,
            decideNoAxScrollFallback(frame(launcherPkg, listOf(horizOnly)), PhoneStep.Backward, homePackages),
        )

        val onlyForward =
            PhoneElement(
                path = "0.1",
                role = PhoneRole.Scroll,
                label = "List",
                bounds = "0 0 1080 1800",
                steps = setOf(PhoneStep.Forward),
            )
        assertEquals(
            NoAxScrollFallback.NoTarget,
            decideNoAxScrollFallback(frame(launcherPkg, listOf(onlyForward)), PhoneStep.Backward, homePackages),
        )

        // Truncated AX tree fails closed so dropped scroll containers cannot trigger blind swipes.
        assertEquals(
            NoAxScrollFallback.NoTarget,
            decideNoAxScrollFallback(
                frame("com.example.canvas", listOf(button), truncated = true),
                PhoneStep.Forward,
                homePackages,
            ),
        )

        // Opposite direction on non-Home Scroll element -> already at edge across all four directions.
        val onlyBackward = onlyForward.copy(steps = setOf(PhoneStep.Backward))
        val onlyLeft = onlyForward.copy(bounds = "0 0 1080 400", steps = setOf(PhoneStep.ScrollLeft))
        val onlyRight = onlyForward.copy(bounds = "0 0 1080 400", steps = setOf(PhoneStep.ScrollRight))
        assertEquals(
            NoAxScrollFallback.ReachedEdge,
            decideNoAxScrollFallback(frame("com.example.app", listOf(onlyForward)), PhoneStep.Backward, homePackages),
        )
        assertEquals(
            NoAxScrollFallback.ReachedEdge,
            decideNoAxScrollFallback(frame("com.example.app", listOf(onlyBackward)), PhoneStep.Forward, homePackages),
        )
        assertEquals(
            NoAxScrollFallback.ReachedEdge,
            decideNoAxScrollFallback(frame("com.example.app", listOf(onlyLeft)), PhoneStep.ScrollRight, homePackages),
        )
        assertEquals(
            NoAxScrollFallback.ReachedEdge,
            decideNoAxScrollFallback(frame("com.example.app", listOf(onlyRight)), PhoneStep.ScrollLeft, homePackages),
        )

        // Non-Home screen with existing AX scroll container lacking the requested axis/steps returns NoTarget.
        val emptyScroll = onlyForward.copy(label = "Locked", steps = emptySet())
        assertEquals(
            NoAxScrollFallback.NoTarget,
            decideNoAxScrollFallback(frame("com.example.app", listOf(horizOnly)), PhoneStep.Forward, homePackages),
        )
        assertEquals(
            NoAxScrollFallback.NoTarget,
            decideNoAxScrollFallback(frame("com.example.app", listOf(emptyScroll)), PhoneStep.Forward, homePackages),
        )

        // Non-Home custom/canvas screen with zero AX scroll containers permits safe-area swipe fallback.
        assertEquals(
            NoAxScrollFallback.SwipeGesture,
            decideNoAxScrollFallback(frame("com.example.canvas", listOf(button)), PhoneStep.Forward, homePackages),
        )
    }

    @Test
    fun executeFallbackSwipeScrollStopsOnWindowChangePauseRevocationAndSafetyFailure() =
        runBlocking {
            val baseFrame =
                PhoneFrame(
                    window = 1,
                    display = 0,
                    rotation = 0,
                    elements = emptyList(),
                    packageName = "com.example.canvas",
                )
            val otherWindowFrame = baseFrame.copy(window = 2)
            val otherDisplayFrame = baseFrame.copy(display = 1)
            val otherRotationFrame = baseFrame.copy(rotation = 1)
            val otherAppFrame = baseFrame.copy(packageName = "com.android.systemui", window = 3)

            fun ok(): JSONObject = JSONObject().put("ok", true)

            fun pausedErr(): JSONObject = computerFailure("paused_by_user", "Paused.")

            fun restrictedErr(): JSONObject = computerFailure("not_allowed", "Restricted.")

            fun unknownErr(): JSONObject = computerFailure("timeout_outcome_unknown", "Unknown.")

            val swipeRegion = GuideVisualBox(0, 0, 500, 1000)

            // 1. repetitions=5 where window/display/rotation changes after swipe 1 dispatches only 1 swipe.
            for (changed in listOf(null, otherWindowFrame, otherDisplayFrame, otherRotationFrame, otherAppFrame)) {
                var dispatches = 0
                val res =
                    executeFallbackSwipeScroll(
                        initialFrame = baseFrame,
                        step = PhoneStep.Forward,
                        repetitions = 5,
                        viewportBox = swipeRegion,
                        clampedFrom = 9,
                        isPaused = { false },
                        isLive = { true },
                        isPermitted = { true },
                        checkSafety = { true },
                        readFrame = { changed },
                        dispatchSwipe = {
                            dispatches++
                            true
                        },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        unknownError = ::unknownErr,
                        acceptedResult = ::ok,
                    )
                assertEquals(1, dispatches)
                assertEquals("scroll_outcome_unverifiable", res.getString("code"))
                assertEquals("unverifiable", res.getString("effect"))
                assertFalse(res.getBoolean("verified"))
                assertEquals(1, res.getInt("steps_executed"))
                assertFalse(res.optBoolean("ok", false))
                assertFalse(res.has("clamped_from"))
            }

            // 2. repetitions=1 where swipe 1 changes window/app returns scroll_outcome_unverifiable (never ok/stale_element).
            for (changed in listOf(null, otherWindowFrame, otherAppFrame)) {
                var dispatches = 0
                val res =
                    executeFallbackSwipeScroll(
                        initialFrame = baseFrame,
                        step = PhoneStep.Forward,
                        repetitions = 1,
                        viewportBox = swipeRegion,
                        isPaused = { false },
                        isLive = { true },
                        isPermitted = { true },
                        checkSafety = { true },
                        readFrame = { changed },
                        dispatchSwipe = {
                            dispatches++
                            true
                        },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        unknownError = ::unknownErr,
                        acceptedResult = ::ok,
                    )
                assertEquals(1, dispatches)
                assertEquals("scroll_outcome_unverifiable", res.getString("code"))
                assertEquals("unverifiable", res.getString("effect"))
                assertFalse(res.getBoolean("verified"))
                assertEquals(1, res.getInt("steps_executed"))
                assertFalse(res.optBoolean("ok", false))
            }

            // 3. Initial pause or safety failure dispatches zero swipes and omits steps_executed/effect.
            var zeroDispatches = 0
            val initialPaused =
                executeFallbackSwipeScroll(
                    initialFrame = baseFrame,
                    step = PhoneStep.Forward,
                    repetitions = 2,
                    viewportBox = swipeRegion,
                    isPaused = { true },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { baseFrame },
                    dispatchSwipe = {
                        zeroDispatches++
                        true
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                )
            assertEquals(0, zeroDispatches)
            assertEquals("paused_by_user", initialPaused.getString("code"))
            assertFalse(initialPaused.has("steps_executed"))
            assertFalse(initialPaused.has("effect"))

            val initialUnsafe =
                executeFallbackSwipeScroll(
                    initialFrame = baseFrame,
                    step = PhoneStep.Forward,
                    repetitions = 2,
                    viewportBox = swipeRegion,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { false },
                    readFrame = { baseFrame },
                    dispatchSwipe = {
                        zeroDispatches++
                        true
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                )
            assertEquals(0, zeroDispatches)
            assertEquals("not_allowed", initialUnsafe.getString("code"))
            assertFalse(initialUnsafe.has("steps_executed"))
            assertFalse(initialUnsafe.has("effect"))

            // 4. Mid-swipe pause returns paused_by_user without executing step 2 or claiming steps_executed/ok.
            var pausedNow = false
            var pausedDispatches = 0
            val midPause =
                executeFallbackSwipeScroll(
                    initialFrame = baseFrame,
                    step = PhoneStep.Forward,
                    repetitions = 3,
                    viewportBox = swipeRegion,
                    isPaused = { pausedNow },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { baseFrame },
                    dispatchSwipe = {
                        pausedDispatches++
                        pausedNow = true
                        false
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                )
            assertEquals(1, pausedDispatches)
            assertEquals("paused_by_user", midPause.getString("code"))
            assertFalse(midPause.has("steps_executed"))
            assertFalse(midPause.optBoolean("ok", false))

            // 5. Pause during settle (both i > 0 and final step) returns paused_by_user with unverifiable effect.
            for (reps in listOf(3, 1)) {
                var settlePaused = false
                var settleDispatches = 0
                val res =
                    executeFallbackSwipeScroll(
                        initialFrame = baseFrame,
                        step = PhoneStep.Forward,
                        repetitions = reps,
                        viewportBox = swipeRegion,
                        isPaused = { settlePaused },
                        isLive = { true },
                        isPermitted = { true },
                        checkSafety = { true },
                        readFrame = { baseFrame },
                        dispatchSwipe = {
                            settleDispatches++
                            true
                        },
                        settle = { settlePaused = true },
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        unknownError = ::unknownErr,
                        acceptedResult = ::ok,
                    )
                assertEquals(1, settleDispatches)
                assertEquals("paused_by_user", res.getString("code"))
                assertEquals("unverifiable", res.getString("effect"))
                assertFalse(res.getBoolean("verified"))
                assertEquals(1, res.getInt("steps_executed"))
            }

            // 6. Non-paused dispatch failure preserves timeout_outcome_unknown without overwriting code.
            for (failAt in listOf(1, 2)) {
                var count = 0
                val res =
                    executeFallbackSwipeScroll(
                        initialFrame = baseFrame,
                        step = PhoneStep.Forward,
                        repetitions = 3,
                        viewportBox = swipeRegion,
                        isPaused = { false },
                        isLive = { true },
                        isPermitted = { true },
                        checkSafety = { true },
                        readFrame = { baseFrame },
                        dispatchSwipe = {
                            count++
                            count < failAt
                        },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        unknownError = ::unknownErr,
                        acceptedResult = ::ok,
                    )
                assertEquals(failAt, count)
                assertEquals("timeout_outcome_unknown", res.getString("code"))
                if (failAt == 1) {
                    assertFalse(res.has("steps_executed"))
                    assertFalse(res.has("effect"))
                } else {
                    assertEquals(1, res.getInt("steps_executed"))
                    assertFalse(res.has("effect"))
                }
            }

            // 7. Closure/revocation returning null frame classifies as not_allowed + unverifiable.
            for (reps in listOf(3, 1)) {
                var live = true
                var dispatches = 0
                val closedRes =
                    executeFallbackSwipeScroll(
                        initialFrame = baseFrame,
                        step = PhoneStep.Forward,
                        repetitions = reps,
                        viewportBox = swipeRegion,
                        isPaused = { false },
                        isLive = { live },
                        isPermitted = { true },
                        checkSafety = { true },
                        readFrame = {
                            live = false
                            null
                        },
                        dispatchSwipe = {
                            dispatches++
                            true
                        },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        unknownError = ::unknownErr,
                        acceptedResult = ::ok,
                    )
                assertEquals(1, dispatches)
                assertEquals("not_allowed", closedRes.getString("code"))
                assertEquals("unverifiable", closedRes.getString("effect"))
                assertFalse(closedRes.getBoolean("verified"))
                assertEquals(1, closedRes.getInt("steps_executed"))

                var perm = true
                var permDispatches = 0
                val permRes =
                    executeFallbackSwipeScroll(
                        initialFrame = baseFrame,
                        step = PhoneStep.Forward,
                        repetitions = reps,
                        viewportBox = swipeRegion,
                        isPaused = { false },
                        isLive = { true },
                        isPermitted = { perm },
                        checkSafety = { true },
                        readFrame = {
                            perm = false
                            null
                        },
                        dispatchSwipe = {
                            permDispatches++
                            true
                        },
                        settle = {},
                        pausedError = ::pausedErr,
                        restrictedError = ::restrictedErr,
                        unknownError = ::unknownErr,
                        acceptedResult = ::ok,
                    )
                assertEquals(1, permDispatches)
                assertEquals("not_allowed", permRes.getString("code"))
                assertEquals("unverifiable", permRes.getString("effect"))
                assertFalse(permRes.getBoolean("verified"))
                assertEquals(1, permRes.getInt("steps_executed"))
            }

            // 8. Final-step revocation on same-window frame and step-2 safety failure return not_allowed + unverifiable.
            var finalPerm = true
            var finalPermDispatches = 0
            val finalRevoked =
                executeFallbackSwipeScroll(
                    initialFrame = baseFrame,
                    step = PhoneStep.Forward,
                    repetitions = 1,
                    viewportBox = swipeRegion,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { finalPerm },
                    checkSafety = { true },
                    readFrame = {
                        finalPerm = false
                        baseFrame
                    },
                    dispatchSwipe = {
                        finalPermDispatches++
                        true
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                )
            assertEquals(1, finalPermDispatches)
            assertEquals("not_allowed", finalRevoked.getString("code"))
            assertEquals("unverifiable", finalRevoked.getString("effect"))
            assertFalse(finalRevoked.getBoolean("verified"))
            assertEquals(1, finalRevoked.getInt("steps_executed"))

            var safe = true
            var unsafeDispatches = 0
            val unsafe =
                executeFallbackSwipeScroll(
                    initialFrame = baseFrame,
                    step = PhoneStep.Forward,
                    repetitions = 3,
                    viewportBox = swipeRegion,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { safe },
                    readFrame = { baseFrame },
                    dispatchSwipe = {
                        unsafeDispatches++
                        safe = false
                        true
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                )
            assertEquals(1, unsafeDispatches)
            assertEquals("not_allowed", unsafe.getString("code"))
            assertEquals("unverifiable", unsafe.getString("effect"))
            assertFalse(unsafe.getBoolean("verified"))
            assertEquals(1, unsafe.getInt("steps_executed"))

            // 9. Healthy blank-canvas same-window 2-step swipe reports effect=unverifiable honestly.
            var healthyDispatches = 0
            val healthy =
                executeFallbackSwipeScroll(
                    initialFrame = baseFrame,
                    step = PhoneStep.Forward,
                    repetitions = 2,
                    viewportBox = swipeRegion,
                    clampedFrom = 8,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { baseFrame },
                    dispatchSwipe = {
                        healthyDispatches++
                        true
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                )
            assertEquals(2, healthyDispatches)
            assertTrue(healthy.getBoolean("ok"))
            assertEquals("unverifiable", healthy.getString("effect"))
            assertFalse(healthy.getBoolean("verified"))
            assertEquals(2, healthy.getInt("steps_executed"))
            assertEquals(8, healthy.getInt("clamped_from"))

            // 10. Healthy 2-step swipe with observable AX movement reports effect=confirmed and verified=true.
            val beforeEl = PhoneElement("0.0", PhoneRole.Button, "Card A", "10 400 200 500")
            val afterEl = PhoneElement("0.0", PhoneRole.Button, "Card A", "10 120 200 220")
            val canvasBefore = baseFrame.copy(elements = listOf(beforeEl))
            val canvasAfter = baseFrame.copy(elements = listOf(afterEl))
            var movedDispatches = 0
            val movedHealthy =
                executeFallbackSwipeScroll(
                    initialFrame = canvasBefore,
                    step = PhoneStep.Forward,
                    repetitions = 2,
                    viewportBox = swipeRegion,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { canvasAfter },
                    dispatchSwipe = {
                        movedDispatches++
                        true
                    },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                )
            assertEquals(2, movedDispatches)
            assertTrue(movedHealthy.getBoolean("ok"))
            assertEquals("confirmed", movedHealthy.getString("effect"))
            assertTrue(movedHealthy.getBoolean("verified"))
            assertEquals(2, movedHealthy.getInt("steps_executed"))
        }

    @Test
    fun scrollExecutorsWireScrollEventsAndPreservePureFactReceipts() =
        runBlocking {
            val feedBox = GuideVisualBox(0, 100, 1080, 1900)
            val feedContainer =
                PhoneElement(
                    path = "0.0",
                    role = PhoneRole.Scroll,
                    label = "Feed",
                    bounds = "0 100 1080 1900",
                    steps = setOf(PhoneStep.Forward, PhoneStep.Backward),
                )
            val docA = PhoneElement("0.d", PhoneRole.Text, "Chapter 1", "40 200 1040 1600")
            val docB = PhoneElement("0.d", PhoneRole.Text, "Chapter 2", "40 200 1040 1600")
            val before = PhoneFrame(7, 0, 0, listOf(feedContainer, docA), packageName = "com.example.shop")
            val after = PhoneFrame(7, 0, 0, listOf(feedContainer, docB), packageName = "com.example.shop")
            val edgeAfter =
                PhoneFrame(
                    7,
                    0,
                    0,
                    listOf(feedContainer.copy(steps = setOf(PhoneStep.Backward)), docB),
                    packageName = "com.example.shop",
                )

            fun ok(): JSONObject = JSONObject().put("ok", true)

            fun pausedErr(): JSONObject = computerFailure("paused_by_user", "Paused.")

            fun restrictedErr(): JSONObject = computerFailure("not_allowed", "Restricted.")

            fun unknownErr(): JSONObject = computerFailure("timeout_outcome_unknown", "Unknown.")

            val matched = ScrollEventFact(105L, "com.example.shop", 7, feedBox, 0, 420)
            val staleEvent = ScrollEventFact(50L, "com.example.shop", 7, feedBox, 0, 420)

            // AX scroll without matching event stays unverifiable on in-place swap.
            var clock = 100L
            val axNoEvent =
                executeAxScroll(
                    initialFrame = before,
                    initialTarget = feedContainer,
                    step = PhoneStep.Forward,
                    amount = 2,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { after },
                    submitStep = { _, _ -> ok() },
                    settle = { clock += 10L },
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                    nowUptimeMs = { clock },
                    readScrollEvents = { since -> listOf(staleEvent).filter { it.uptimeMs >= since } },
                )
            assertEquals("unverifiable", axNoEvent.getString("effect"))
            assertFalse(axNoEvent.getBoolean("verified"))
            assertEquals(1, axNoEvent.getInt("steps_executed"))

            // AX scroll confirms in-place swap when target-window/source scroll event arrives after dispatch.
            var clock2 = 100L
            val axWithEvent =
                executeAxScroll(
                    initialFrame = before,
                    initialTarget = feedContainer,
                    step = PhoneStep.Forward,
                    amount = 1,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { after },
                    submitStep = { _, _ ->
                        clock2 += 5L
                        ok()
                    },
                    settle = { clock2 += 5L },
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                    nowUptimeMs = { clock2 },
                    readScrollEvents = { since -> listOf(matched).filter { it.uptimeMs >= since } },
                )
            assertEquals("confirmed", axWithEvent.getString("effect"))
            assertTrue(axWithEvent.getBoolean("verified"))
            assertEquals(1, axWithEvent.getInt("steps_executed"))

            // ReachedEdge + no scroll event preserves reached_edge=true and verified=false.
            val edgeUnverifiable =
                executeAxScroll(
                    initialFrame = before,
                    initialTarget = feedContainer,
                    step = PhoneStep.Forward,
                    amount = 1,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { edgeAfter },
                    submitStep = { _, _ -> ok() },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                )
            assertEquals("unverifiable", edgeUnverifiable.getString("effect"))
            assertFalse(edgeUnverifiable.getBoolean("verified"))
            assertTrue(edgeUnverifiable.getBoolean("reached_edge"))
            assertEquals(1, edgeUnverifiable.getInt("steps_executed"))

            // Fallback swipe forwards scroll events captured after swipe start.
            val swipeBefore = PhoneFrame(7, 0, 0, listOf(docA), packageName = "com.example.shop")
            val swipeAfter = PhoneFrame(7, 0, 0, listOf(docB), packageName = "com.example.shop")
            val swipeNoEvent =
                executeFallbackSwipeScroll(
                    initialFrame = swipeBefore,
                    step = PhoneStep.Forward,
                    repetitions = 1,
                    viewportBox = feedBox,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { swipeAfter },
                    dispatchSwipe = { true },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                    nowUptimeMs = { 100L },
                    readScrollEvents = { emptyList() },
                )
            assertEquals("unverifiable", swipeNoEvent.getString("effect"))
            assertFalse(swipeNoEvent.getBoolean("verified"))

            val swipeWithEvent =
                executeFallbackSwipeScroll(
                    initialFrame = swipeBefore,
                    step = PhoneStep.Forward,
                    repetitions = 1,
                    viewportBox = feedBox,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    checkSafety = { true },
                    readFrame = { swipeAfter },
                    dispatchSwipe = { true },
                    settle = {},
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    unknownError = ::unknownErr,
                    acceptedResult = ::ok,
                    nowUptimeMs = { 100L },
                    readScrollEvents = { since -> listOf(matched).filter { it.uptimeMs >= since } },
                )
            assertEquals("confirmed", swipeWithEvent.getString("effect"))
            assertTrue(swipeWithEvent.getBoolean("verified"))

            // Multi-step AX scroll resets stepStartMs so step 0's event cannot confirm step 1.
            val docC = PhoneElement("0.d", PhoneRole.Text, "Chapter 3", "40 200 1040 1600")
            val after2 = PhoneFrame(7, 0, 0, listOf(feedContainer, docC), packageName = "com.example.shop")
            var multiClock = 100L
            val multiEvents = ArrayList<ScrollEventFact>()
            var submitCount = 0
            val multiRes =
                executeAxScroll(
                    initialFrame = before,
                    initialTarget = feedContainer,
                    step = PhoneStep.Forward,
                    amount = 2,
                    isPaused = { false },
                    isLive = { true },
                    isPermitted = { true },
                    readFrame = { if (submitCount == 1) after else after2 },
                    submitStep = { _, _ ->
                        submitCount++
                        if (submitCount == 1) {
                            multiEvents.add(ScrollEventFact(multiClock + 2L, "com.example.shop", 7, feedBox, 0, 420))
                        }
                        multiClock += 5L
                        ok()
                    },
                    settle = { multiClock += 20L },
                    pausedError = ::pausedErr,
                    restrictedError = ::restrictedErr,
                    acceptedResult = ::ok,
                    nowUptimeMs = { multiClock },
                    readScrollEvents = { since -> multiEvents.filter { it.uptimeMs >= since } },
                )
            assertEquals(2, submitCount)
            assertEquals("unverifiable", multiRes.getString("effect"))
            assertFalse(multiRes.getBoolean("verified"))
            assertEquals(2, multiRes.getInt("steps_executed"))

            // Pure-fact receipt wording: no prescribed agent recovery command.
            for (msg in listOf(
                unverifiableScrollAfterInput(1).getString("message").lowercase(),
                unverifiableScrollProgressResult(1).getString("message").lowercase(),
            )) {
                assertFalse(msg.contains("re-capture"))
                assertFalse(msg.contains("retrying"))
            }
        }

    @Test fun listAppsPayloadIncludesActiveOnlyWhenForegroundIsProven() {
        val apps =
            listOf(
                ListedAppEntry("com.example.chat", "轻聊"),
                ListedAppEntry("com.example.notes", "便签"),
            )
        val pidFor: (String) -> Int = { pkg -> if (pkg == "com.example.chat") 7 else 9 }

        val proven = buildListAppsPayload(apps, pidFor, provenForegroundPackage = "com.example.chat").getJSONArray("apps")
        assertEquals(2, proven.length())
        assertTrue(proven.getJSONObject(0).getBoolean("active"))
        assertFalse(proven.getJSONObject(0).has("running"))
        assertFalse(proven.getJSONObject(1).getBoolean("active"))
        assertFalse(proven.getJSONObject(1).has("running"))

        val otherForeground = buildListAppsPayload(apps, pidFor, provenForegroundPackage = "com.example.home").getJSONArray("apps")
        assertFalse(otherForeground.getJSONObject(0).getBoolean("active"))
        assertFalse(otherForeground.getJSONObject(1).getBoolean("active"))
        assertFalse(otherForeground.getJSONObject(0).has("running"))

        val unknown = buildListAppsPayload(apps, pidFor, provenForegroundPackage = null).getJSONArray("apps")
        assertFalse(unknown.getJSONObject(0).has("active"))
        assertFalse(unknown.getJSONObject(1).has("active"))
        assertFalse(unknown.getJSONObject(0).has("running"))
        assertFalse(unknown.getJSONObject(1).has("running"))
    }

    @Test fun pixelCaptureFailureReportsPausedBeforeStaleOrRestricted() {
        val pausedErr = { JSONObject().put("code", "paused_by_user") }
        val staleErr = { JSONObject().put("code", "stale_element") }
        val restrictedErr = { JSONObject().put("code", "not_allowed") }

        assertEquals("paused_by_user", resolvePixelCaptureFailure(true, false, pausedErr, staleErr, restrictedErr).getString("code"))
        assertEquals("paused_by_user", resolvePixelCaptureFailure(true, true, pausedErr, staleErr, restrictedErr).getString("code"))
        assertEquals("stale_element", resolvePixelCaptureFailure(false, true, pausedErr, staleErr, restrictedErr).getString("code"))
        assertEquals("not_allowed", resolvePixelCaptureFailure(false, false, pausedErr, staleErr, restrictedErr).getString("code"))
    }

    @Test fun classifyLaunchForegroundObservationCoversReadyPendingBlockedAndTakeover() {
        val homeBaseline = LaunchForegroundBaseline("com.example.home", 10)
        val unknownBaseline = LaunchForegroundBaseline(null, UNDEFINED_ACCESSIBILITY_WINDOW_ID)

        // Single atomic pre-launch decision refuses unauthorized system overlay before sending launch.
        assertSame(
            PreLaunchForegroundDecision.AlreadyReady,
            decidePreLaunchForeground("com.example.chat", "com.example.chat", 20, false, "com.example.chat"),
        )
        assertSame(
            PreLaunchForegroundDecision.AlreadyReady,
            decidePreLaunchForeground("com.example.chat", "com.example.chat", 20, true, "com.example.chat"),
        )
        assertSame(
            PreLaunchForegroundDecision.Blocked,
            decidePreLaunchForeground("com.example.chat", "com.example.chat", 20, false, null),
        )
        assertSame(
            PreLaunchForegroundDecision.TakenOverBeforeLaunch,
            decidePreLaunchForeground("com.example.chat", null, 30, true, null),
        )
        assertSame(
            PreLaunchForegroundDecision.TakenOverBeforeLaunch,
            decidePreLaunchForeground("com.example.chat", "com.android.systemui", 30, true, "com.android.systemui"),
        )
        assertEquals(
            PreLaunchForegroundDecision.Proceed(homeBaseline),
            decidePreLaunchForeground("com.example.chat", "com.example.home", 10, false, "com.example.home"),
        )
        assertEquals(
            PreLaunchForegroundDecision.Proceed(unknownBaseline),
            decidePreLaunchForeground("com.example.chat", null, 99, false, null),
        )

        // Post-launch observation enforces exact baseline window identity (no loose system-window boolean).
        assertSame(
            LaunchForegroundObservation.TargetReady,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, "com.example.chat", 20, false, "com.example.chat"),
        )
        assertSame(
            LaunchForegroundObservation.TargetReady,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, "com.example.chat", 20, true, "com.example.chat"),
        )
        assertSame(
            LaunchForegroundObservation.Pending,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, "com.example.home", 10, false, "com.example.home"),
        )
        assertSame(
            LaunchForegroundObservation.Pending,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, null, -1, false, null),
        )
        assertSame(
            LaunchForegroundObservation.Pending,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, "   ", 10, false, null),
        )
        assertSame(
            LaunchForegroundObservation.TargetBlocked,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, "com.example.chat", 20, false, null),
        )
        // Same package with a DIFFERENT windowId (e.g. new dialog inside initial app) counts as takeover.
        assertSame(
            LaunchForegroundObservation.OtherForegroundTakenOver,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, "com.example.home", 11, false, "com.example.home"),
        )
        assertSame(
            LaunchForegroundObservation.OtherForegroundTakenOver,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, "com.example.shop", 40, false, "com.example.shop"),
        )
        assertSame(
            LaunchForegroundObservation.OtherForegroundTakenOver,
            classifyLaunchForegroundObservation("com.example.chat", unknownBaseline, "com.example.home", 10, false, "com.example.home"),
        )
        assertSame(
            LaunchForegroundObservation.OtherForegroundTakenOver,
            classifyLaunchForegroundObservation("com.example.chat", homeBaseline, null, 30, true, null),
        )
        assertSame(
            LaunchForegroundObservation.OtherForegroundTakenOver,
            classifyLaunchForegroundObservation("com.example.chat", unknownBaseline, null, 30, true, null),
        )
    }

    @Test fun awaitLaunchTargetReadyCoversWarmColdAbortTimeoutCancellationAndHonestFailure() =
        runBlocking {
            // Warm / already-ready fast path returns immediately with zero waits.
            var warmWaits = 0
            assertSame(
                LaunchReadinessResult.Ready,
                awaitLaunchTargetReady(
                    isPaused = { false },
                    isLive = { true },
                    isTargetControlAllowed = { true },
                    observeForeground = { LaunchForegroundObservation.TargetReady },
                    nowUptimeMs = { 100L },
                    awaitSignal = { warmWaits++ },
                ),
            )
            assertEquals(0, warmWaits)

            // Cold transition waits on signals until target becomes ready.
            val coldStates =
                ArrayDeque(
                    listOf(
                        LaunchForegroundObservation.Pending,
                        LaunchForegroundObservation.Pending,
                        LaunchForegroundObservation.TargetReady,
                    ),
                )
            var coldTime = 0L
            var coldWaits = 0
            assertSame(
                LaunchReadinessResult.Ready,
                awaitLaunchTargetReady(
                    timeoutMs = 5_000L,
                    pollIntervalMs = 100L,
                    isPaused = { false },
                    isLive = { true },
                    isTargetControlAllowed = { true },
                    observeForeground = { coldStates.removeFirst() },
                    nowUptimeMs = { coldTime },
                    awaitSignal = { maxWait ->
                        coldWaits++
                        coldTime += maxWait
                    },
                ),
            )
            assertEquals(2, coldWaits)

            // Pause / touch-yield aborts immediately.
            var paused = false
            assertSame(
                LaunchReadinessResult.Paused,
                awaitLaunchTargetReady(
                    isPaused = { paused },
                    isLive = { true },
                    isTargetControlAllowed = { true },
                    observeForeground = { LaunchForegroundObservation.Pending },
                    nowUptimeMs = { 0L },
                    awaitSignal = { paused = true },
                ),
            )

            // Revocation / control loss aborts immediately.
            var allowed = true
            assertSame(
                LaunchReadinessResult.Restricted,
                awaitLaunchTargetReady(
                    isPaused = { false },
                    isLive = { true },
                    isTargetControlAllowed = { allowed },
                    observeForeground = { LaunchForegroundObservation.Pending },
                    nowUptimeMs = { 0L },
                    awaitSignal = { allowed = false },
                ),
            )
            assertSame(
                LaunchReadinessResult.Restricted,
                awaitLaunchTargetReady(
                    isPaused = { false },
                    isLive = { false },
                    isTargetControlAllowed = { true },
                    observeForeground = { LaunchForegroundObservation.TargetReady },
                    nowUptimeMs = { 0L },
                    awaitSignal = {},
                ),
            )

            // Blocked target screen fails immediately without waiting for timeout.
            var blockedWaits = 0
            assertSame(
                LaunchReadinessResult.Restricted,
                awaitLaunchTargetReady(
                    isPaused = { false },
                    isLive = { true },
                    isTargetControlAllowed = { true },
                    observeForeground = { LaunchForegroundObservation.TargetBlocked },
                    nowUptimeMs = { 0L },
                    awaitSignal = { blockedWaits++ },
                ),
            )
            assertEquals(0, blockedWaits)

            // Another foreground window taking over returns TakenOver immediately.
            var takeoverWaits = 0
            assertSame(
                LaunchReadinessResult.TakenOver,
                awaitLaunchTargetReady(
                    isPaused = { false },
                    isLive = { true },
                    isTargetControlAllowed = { true },
                    observeForeground = { LaunchForegroundObservation.OtherForegroundTakenOver },
                    nowUptimeMs = { 0L },
                    awaitSignal = { takeoverWaits++ },
                ),
            )
            assertEquals(0, takeoverWaits)

            // Pause and revocation take strict precedence even when observeForeground sees takeover/block.
            var pauseFlipped = false
            assertSame(
                LaunchReadinessResult.Paused,
                awaitLaunchTargetReady(
                    isPaused = { pauseFlipped },
                    isLive = { true },
                    isTargetControlAllowed = { true },
                    observeForeground = {
                        pauseFlipped = true
                        LaunchForegroundObservation.OtherForegroundTakenOver
                    },
                    nowUptimeMs = { 0L },
                    awaitSignal = {},
                ),
            )
            var liveFlipped = true
            assertSame(
                LaunchReadinessResult.Restricted,
                awaitLaunchTargetReady(
                    isPaused = { false },
                    isLive = { liveFlipped },
                    isTargetControlAllowed = { true },
                    observeForeground = {
                        liveFlipped = false
                        LaunchForegroundObservation.OtherForegroundTakenOver
                    },
                    nowUptimeMs = { 0L },
                    awaitSignal = {},
                ),
            )

            // Bounded timeout expires honestly.
            var timeoutClock = 1_000L
            var timeoutWaits = 0
            assertSame(
                LaunchReadinessResult.TimedOut,
                awaitLaunchTargetReady(
                    timeoutMs = 250L,
                    pollIntervalMs = 100L,
                    isPaused = { false },
                    isLive = { true },
                    isTargetControlAllowed = { true },
                    observeForeground = { LaunchForegroundObservation.Pending },
                    nowUptimeMs = { timeoutClock },
                    awaitSignal = { maxWait ->
                        timeoutWaits++
                        timeoutClock += maxWait
                    },
                ),
            )
            assertEquals(3, timeoutWaits)
            assertEquals(1_250L, timeoutClock)

            // Coroutine cancellation propagates cleanly.
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val job =
                async {
                    awaitLaunchTargetReady(
                        isPaused = { false },
                        isLive = { true },
                        isTargetControlAllowed = { true },
                        observeForeground = { LaunchForegroundObservation.Pending },
                        nowUptimeMs = { 0L },
                        awaitSignal = {
                            entered.complete(Unit)
                            gate.await()
                        },
                    )
                }
            entered.await()
            job.cancel()
            val cancelled = runCatching { job.await() }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $cancelled", cancelled is CancellationException)

            // Unconfirmed launch responses never claim target_selected=true or verified=true.
            val timedOutPayload = launchOutcomeUnconfirmed(takenOver = false)
            val takenOverPayload = launchOutcomeUnconfirmed(takenOver = true)
            for (payload in listOf(timedOutPayload, takenOverPayload)) {
                assertTrue(payload.getBoolean("isError"))
                assertFalse(payload.getBoolean("ok"))
                assertEquals("timeout_outcome_unknown", payload.getString("code"))
                assertEquals("unverifiable", payload.getString("effect"))
                assertFalse(payload.getBoolean("verified"))
                assertFalse(payload.getBoolean("target_selected"))
            }
            assertNotEquals(timedOutPayload.getString("message"), takenOverPayload.getString("message"))
            assertTrue(timedOutPayload.getString("message").contains("timeout"))
            assertTrue(takenOverPayload.getString("message").contains("another window"))
        }

    @Test
    fun parsePhoneComputerExecutionSeparatesInvalidArgsAndUnsupportedActionsFromDenied() {
        var performCalls = 0
        val perform: suspend (PhoneComputerCall) -> JSONObject = {
            performCalls++
            JSONObject().put("ok", true)
        }
        for (bad in listOf(
            """{"action":"scroll","direction":"up","amount":15}""" to "scroll amount",
            """{"action":"scroll","direction":"up","amount":0}""" to "scroll amount",
            """{"action":"scroll","direction":"diag","amount":2}""" to "scroll direction",
            """{"action":"wait","seconds":99}""" to "wait seconds",
            """{"action":"resume"}""" to "Unsupported computer_use action on this phone: resume.",
            """{"action":"program"}""" to "Unsupported computer_use action on this phone: program.",
            """{"action":"host_call"}""" to "Unsupported computer_use action on this phone: host_call.",
            """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"scroll","direction":"up","amount":15}]}""" to
                "Step 1: Invalid scroll amount",
            """{"action":"run_steps","steps":[{"action":"resume"}]}""" to "Step 0: Unsupported computer_use action on this phone: resume.",
            """{"action":"run_steps","capture_after":true,"steps":[{"action":"wait","seconds":0.5}]}""" to "non-wait step",
            """{"action":"run_steps","extra_secret_key":1,"steps":[{"action":"wait","seconds":0.5}]}""" to "Invalid run_steps argument.",
        )) {
            val res = parsePhoneComputerExecution(bad.first, { true }, perform) as PhoneComputerParseResult.Rejected
            assertEquals(PHONE_OUTCOME_INVALID_CODE, res.code)
            assertTrue("Expected '${bad.second}' in '${res.reason}'", res.reason.contains(bad.second))
            assertFalse("Must not echo untrusted key", res.reason.contains("extra_secret_key"))
        }
        assertEquals(0, performCalls)

        // Malformed, empty, missing-action, and unknown top-level actions stay not_allowed.
        for (deniedDetail in listOf("", "not json", "{}", """{"action":"terminal"}""")) {
            val res = parsePhoneComputerExecution(deniedDetail, { true }, perform) as PhoneComputerParseResult.Rejected
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, res.code)
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, res.reason)
        }

        // Auth check ALWAYS runs first: revoked, unregistered, or replaced instance returns not_allowed even for invalid args or resume.
        val grants = PhoneProfileGrants()
        grants.retain(listOf("iris"))
        val access = grants.capture("iris")
        val scope = PhoneCallScope("s", "e", NativeAdmission("r", 1))
        val issuer = PhoneComputerAccess("acct", "iris", "dev", access) { _, _, _, _ -> JSONObject().put("ok", true) }
        val other = PhoneComputerAccess("acct", "iris", "dev", access) { _, _, _, _ -> JSONObject().put("ok", true) }
        val unreg =
            issuer.executionResult(scope, """{"action":"scroll","direction":"up","amount":15}""", { true })
                as PhoneComputerParseResult.Rejected
        assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, unreg.code)
        assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, unreg.reason)

        issuer.register()
        try {
            val authedInvalid =
                issuer.executionResult(scope, """{"action":"scroll","direction":"up","amount":15}""", { true })
                    as PhoneComputerParseResult.Rejected
            assertEquals(PHONE_OUTCOME_INVALID_CODE, authedInvalid.code)

            val replaced =
                other.executionResult(scope, """{"action":"scroll","direction":"up","amount":15}""", { true })
                    as PhoneComputerParseResult.Rejected
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, replaced.code)
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, replaced.reason)

            grants.reset()
            val revokedInvalid =
                issuer.executionResult(scope, """{"action":"scroll","direction":"up","amount":15}""", { true })
                    as PhoneComputerParseResult.Rejected
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, revokedInvalid.code)
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, revokedInvalid.reason)
            val revokedResume =
                issuer.executionResult(scope, """{"action":"resume"}""", { true })
                    as PhoneComputerParseResult.Rejected
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, revokedResume.code)
            assertEquals(PHONE_OUTCOME_EXPLICIT_DENIED_REASON, revokedResume.reason)
        } finally {
            issuer.close()
        }
        assertEquals(0, performCalls)
    }
}
