package app.hermes.android

import app.hermes.android.gateway.LocalCalendarResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WeeklyReminderBridgeTest {
    private class Fixture(
        scope: TestScope,
    ) : LocalWeeklyReminderRoute,
        AutoCloseable {
        val subject = MobileGrantSubject("https://phone.local", "account", "phone", "rose")
        val initial = WeeklyReminderAccess(subject, 1L, 2L, null, GrantTransferGeneration("", 0L, 0L), setOf("first"))
        var granted: WeeklyReminderAccess? = initial
        val owner = PhoneCallScope("chat", "epoch", NativeAdmission("run", 9))
        var running: PhoneCallScope? = owner
        var selected = true
        val transport = PhoneBridgeAccess(null, null, PhoneProfileAccess(), weeklyAccess = initial)
        val replies = mutableListOf<JSONObject>()
        val pluginReplies = mutableListOf<JSONObject>()
        var received: JSONObject? = null
        var calls = 0
        var action: suspend (() -> Boolean) -> LocalCalendarResponse = { LocalCalendarResponse(200, JSONObject().put("saved", true)) }
        val bridge =
            PhoneBridge(
                device = transport.deviceId,
                profile = subject.botProfile,
                protocol = PhoneProtocol(false, false, false),
                parent = scope,
                phoneLock =
                    object : PhoneLock {
                        override fun unlocked() = true

                        override fun observe(onLock: () -> Unit) = AutoCloseable {}
                    },
                profileAccess = transport.profileAccess,
                current = { false }, // No other phone capability is available.
                accountCurrent = { selected },
                scope = { sid -> running?.takeIf { it.session == sid } },
                canWrite = false,
                approve = { _, _ -> error("Unexpected file approval") },
                onPhone = { _, _, _ -> error("Unexpected device call") },
                clock = { 0L },
                create = { _, _, _ -> error("Unexpected device operation") },
                send = { replies.add(it) },
                sendCommittedCalendar = { pluginReplies.add(it) },
                dispatcher = StandardTestDispatcher(scope.testScheduler),
                deviceBridgeEnabled = transport.hasDeviceBridge,
                weeklyReminder = this,
                weeklyAccess = transport.weeklyAccess,
            )

        override fun access() = granted

        override suspend fun execute(
            access: WeeklyReminderAccess,
            owner: PhoneCallScope,
            payload: JSONObject,
            isCancelled: () -> Boolean,
        ): LocalCalendarResponse {
            assertEquals(granted, access)
            assertEquals(this.owner, owner)
            received = payload
            calls++
            return action(isCancelled)
        }

        override fun close() = bridge.close()
    }

    private fun frame(id: String = "srq-one") =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", "plugin.request")
            .put(
                "params",
                JSONObject()
                    .put("plugin", "phone_weekly_reminder")
                    .put("name", "reminders.weekly")
                    .put("session_id", "chat")
                    .put(
                        "payload",
                        JSONObject()
                            .put("channel", "LOCAL_WEEKLY_REMINDER")
                            .put("idempotency_key", "a".repeat(64))
                            .put("call_id", "call")
                            .put(
                                "request",
                                JSONObject()
                                    .put("label", "Practice")
                                    .put("time", "09:30")
                                    .put("weekdays", JSONArray().put("monday")),
                            ),
                    ),
            )

    private fun JSONObject.value() = getJSONObject("result").getJSONObject("value")

    @Test
    fun reminderOnlyUsesServerRequestsWithoutADeviceOrCalendarGrant() =
        runTest {
            Fixture(this).use { f ->
                assertFalse(f.transport.hasDeviceBridge)
                assertFalse(f.transport.hasCalendar)
                assertTrue(f.transport.hasPlugins)
                assertTrue(f.transport.sameTransport(null))
                val request = frame()
                f.bridge.receivePluginRequest(request)
                runCurrent()
                assertSame(request.getJSONObject("params").getJSONObject("payload"), f.received)
                assertTrue(
                    f.pluginReplies
                        .single()
                        .value()
                        .getBoolean("saved"),
                )
                val device = frame("srq-file").put("method", "device.authorize")
                device.getJSONObject("params").put("device_id", "phone").put("profile", "rose")
                f.bridge.receive(device)
                assertEquals(
                    4403,
                    f.replies
                        .last()
                        .getJSONObject("error")
                        .getInt("code"),
                )
            }
        }

    @Test
    fun onceConsumptionDoesNotCancelItsOwnReceiptOrEnableAnotherCall() =
        runTest {
            Fixture(this).use { f ->
                f.action = { cancelled ->
                    f.granted = null
                    f.bridge.weeklyAccess = null
                    assertFalse(cancelled())
                    LocalCalendarResponse(200, JSONObject().put("saved", true), committed = true)
                }
                f.bridge.receivePluginRequest(frame())
                runCurrent()
                assertTrue(
                    f.pluginReplies
                        .single()
                        .value()
                        .getBoolean("saved"),
                )
                assertTrue(f.replies.isEmpty())
                f.bridge.receivePluginRequest(frame("srq-two"))
                val refusal = f.replies.single().value()
                assertEquals("authorization_revoked", refusal.getString("code"))
                assertEquals(WeeklyReminderProtocol.ACCESS_UNAVAILABLE, refusal.getString("error"))
                assertTrue(refusal.getString("error").contains("Reminders"))
                f.bridge.receivePluginRequest(frame())
                assertEquals(
                    4403,
                    f.replies
                        .last()
                        .getJSONObject("error")
                        .getInt("code"),
                )
                assertEquals(1, f.calls)
            }
        }

    @Test
    fun lostGrantMustNotTurnAnUncertainWriteIntoAnExplicitRefusal() =
        runTest {
            Fixture(this).use { f ->
                f.action = {
                    f.granted = null
                    f.bridge.weeklyAccess = null
                    LocalCalendarResponse(409, JSONObject().put("code", "outcome_unknown"))
                }
                f.bridge.receivePluginRequest(frame())
                runCurrent()
                val body = f.pluginReplies.single().value()
                assertEquals("outcome_unknown", body.getString("code"))
            }
        }

    @Test
    fun delayedRequestCannotUseAnotherDeviceBotOrSession() =
        runTest {
            Fixture(this).use { f ->
                f.bridge.receivePluginRequest(frame())
                f.granted = f.initial.copy(subject = f.subject.copy(deviceId = "other"))
                f.bridge.weeklyAccess = f.granted
                runCurrent()
                assertEquals(
                    "authorization_revoked",
                    f.pluginReplies
                        .single()
                        .value()
                        .getString("code"),
                )
                for (field in listOf("profile", "session_id", "plugin", "name")) {
                    val request = frame("srq-$field")
                    request.getJSONObject("params").put(field, "other")
                    f.bridge.receivePluginRequest(request)
                    runCurrent()
                    assertTrue(f.replies.last().has("error"))
                }
                assertEquals(4, f.replies.size)
                assertNull(f.received)
            }
        }

    @Test
    fun replacementGrantForTheSameDeviceCannotAuthorizeAnEarlierFrame() =
        runTest {
            val changes =
                listOf<(WeeklyReminderAccess) -> WeeklyReminderAccess>(
                    { it.copy(registrationEpoch = 10L) },
                    { it.copy(sessionEpoch = 10L) },
                    { it.copy(scopeGeneration = 10L) },
                    { it.copy(generation = it.generation.copy(global = "changed")) },
                    { it.copy(generation = it.generation.copy(subject = 10L)) },
                    { it.copy(generation = it.generation.copy(capability = 10L)) },
                    { it.copy(grantIds = setOf("second")) },
                )
            for (change in changes) {
                Fixture(this).use { f ->
                    f.bridge.receivePluginRequest(frame())
                    f.granted = change(f.initial)
                    f.bridge.weeklyAccess = f.granted
                    runCurrent()
                    assertEquals(0, f.calls)
                    val refusal = f.pluginReplies.single().value()
                    assertEquals("authorization_revoked", refusal.getString("code"))
                    f.bridge.receivePluginRequest(frame("srq-fresh"))
                    runCurrent()
                    assertEquals(1, f.calls)
                }
            }
        }

    @Test
    fun conflictingOwnerEchoesNeverReachTheAction() =
        runTest {
            Fixture(this).use { f ->
                val request = frame()
                request.getJSONObject("params").put("ref", JSONObject().put("profile", "lily").put("session_id", "other"))
                f.bridge.receivePluginRequest(request)
                val wrongParent = frame("srq-parent")
                wrongParent.getJSONObject("params").put("parent_session_id", "other")
                f.bridge.receivePluginRequest(wrongParent)
                runCurrent()
                assertEquals(0, f.calls)
                assertEquals(2, f.replies.size)
                assertTrue(f.replies.all { it.getJSONObject("error").getInt("code") == 4403 })
            }
        }

    @Test
    fun repeatedRequestWhilePendingCannotRaceTheActualReply() =
        runTest {
            Fixture(this).use { f ->
                f.bridge.receivePluginRequest(frame())
                assertTrue(f.bridge.pendingPlugin("srq-one")?.isActive == true)
                f.bridge.receivePluginRequest(frame())
                assertTrue(f.replies.isEmpty())
                runCurrent()
                assertNull(f.bridge.pendingPlugin("srq-one"))
                assertEquals(1, f.calls)
                val body = f.pluginReplies.single().value()
                assertTrue(body.getBoolean("saved"))
            }
        }

    @Test
    fun onlyMatchingCancellationStopsPendingAction() =
        runTest {
            Fixture(this).use { f ->
                var stopped = false
                f.action = { cancelled ->
                    try {
                        awaitCancellation()
                    } finally {
                        stopped = cancelled()
                    }
                }
                f.bridge.receivePluginRequest(frame())
                runCurrent()
                f.bridge.withdraw("other", "srq-one", plugin = true)
                f.bridge.withdraw("chat", "srq-one", plugin = false)
                f.bridge.detach("chat", f.owner.copy(epoch = "old"))
                runCurrent()
                assertFalse(stopped)
                f.bridge.withdraw("chat", "srq-one", plugin = true)
                runCurrent()
                assertTrue(stopped)
                assertTrue(f.pluginReplies.single().has("error"))
                assertTrue(f.replies.isEmpty())
            }
        }

    @Test
    fun changingAnotherCapabilityDoesNotLoseThePendingReceipt() =
        runTest {
            for (saved in listOf(true, false)) {
                Fixture(this).use { f ->
                    f.action = { cancelled ->
                        f.bridge.close(keepWeeklyRequests = true)
                        assertFalse(cancelled())
                        if (saved) {
                            LocalCalendarResponse(200, JSONObject().put("saved", true), committed = true)
                        } else {
                            LocalCalendarResponse(409, JSONObject().put("code", "outcome_unknown"))
                        }
                    }
                    f.bridge.receivePluginRequest(frame())
                    runCurrent()
                    val body = f.pluginReplies.single().value()
                    if (saved) assertTrue(body.getBoolean("saved")) else assertEquals("outcome_unknown", body.getString("code"))
                    assertTrue(f.replies.isEmpty())
                }
            }
        }

    @Test
    fun committedResultCannotFollowASwitchedAccountEpochOrAdmission() =
        runTest {
            for (switch in listOf("account", "epoch", "admission", "stop")) {
                Fixture(this).use { f ->
                    f.action = { cancelled ->
                        when (switch) {
                            "account" -> f.selected = false
                            "epoch" -> f.running = f.owner.copy(epoch = "next")
                            "admission" -> f.running = f.owner.copy(run = NativeAdmission("run", 10))
                            "stop" -> f.running = null
                        }
                        assertTrue(cancelled())
                        LocalCalendarResponse(200, JSONObject().put("saved", true), committed = true)
                    }
                    f.bridge.receivePluginRequest(frame())
                    runCurrent()
                    assertTrue(f.pluginReplies.isEmpty())
                    assertTrue(f.replies.single().has("error"))
                }
            }
        }
}
