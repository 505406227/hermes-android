package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaskInterjectionTest {
    private fun queued() =
        JSONObject()
            .put("status", "queued")
            .put("text", "补充")
            .put("execution_generation", 4)
            .put("authority_epoch", 3)

    @Test fun queuedTextNeedsTheExactEchoAndNoContradictorySignal() {
        val target = RunningTarget("default", "a", "epoch", NativeAdmission("turn", 4))

        fun JSONObject.read() = steerDelivery(target, "补充")
        assertEquals(SteerDelivery.Accepted, queued().read())
        assertEquals(SteerDelivery.Rejected, queued().put("status", "rejected").put("delivered", false).read())
        val invalid =
            listOf(
                queued().put("text", "别人"),
                queued().apply { remove("text") },
                queued().put("execution_generation", 5),
                queued().put("authority_epoch", -1),
                queued().put("success", false),
                queued().put("ref", JSONObject().put("session_id", "b")),
                queued().put("ref", JSONObject().put("admission_id", "other")),
                queued().put("ref", JSONObject().put("replay_epoch", "earlier")),
                queued().put("status", "rejected"),
                queued().put("status", "rejected").put("delivered", false).put("accepted", true),
            )
        invalid.forEach { assertEquals(SteerDelivery.Unknown, it.read()) }
    }

    @Test fun imageOnlySteerRequiresTheOriginalRunAndRejectsContradictoryNestedSignals() {
        val target = RunningTarget("default", "a", "epoch", NativeAdmission("turn", 4))

        fun image() = queued().put("text", "")

        fun JSONObject.read() = steerDelivery(target, "")
        assertEquals(SteerDelivery.Accepted, image().read())
        assertEquals(SteerDelivery.Unknown, image().apply { remove("text") }.read())
        val fields =
            listOf(
                "profile" to "other",
                "session_id" to "other",
                "status" to "rejected",
                "success" to false,
                "accepted" to false,
                "delivered" to false,
                "ok" to false,
                "error" to "denied",
                "text" to "other",
                "execution_generation" to 5,
                "admission_id" to "other",
                "replay_epoch" to "other",
            )
        for ((field, value) in fields) {
            assertEquals(field, SteerDelivery.Unknown, image().put(field, value).read())
            assertEquals(field, SteerDelivery.Unknown, image().put("ref", JSONObject().put(field, value)).read())
        }
        assertEquals(SteerDelivery.Unknown, image().put("ref", 1).read())
        assertEquals(SteerDelivery.Unknown, image().put("ref", JSONObject().put("authority_epoch", 42)).read())
        val refused = image().put("status", "rejected").put("delivered", false)
        assertEquals(SteerDelivery.Rejected, refused.read())
        assertEquals(SteerDelivery.Unknown, refused.put("ref", JSONObject().put("accepted", true)).read())
    }

    @Test fun steerChecksOptionalBotAliasesBeforeAcceptingOrReleasingTextAndImages() {
        val target = RunningTarget("default", "a", "epoch", NativeAdmission("turn", 4))
        for (text in listOf("补充", "")) {
            for (refused in listOf(false, true)) {
                val expected = if (refused) SteerDelivery.Rejected else SteerDelivery.Accepted

                fun ack() =
                    queued().put("text", text).apply {
                        if (refused) {
                            put("status", "rejected")
                            put("delivered", false)
                            put("ok", false)
                        } else {
                            put("submission_id", "a".repeat(32))
                        }
                    }

                fun JSONObject.read() = steerDelivery(target, text)

                assertEquals(expected, ack().read())
                for (field in listOf("profile_name", "bot_profile", "profile_id")) {
                    assertEquals(expected, ack().put(field, target.profile).read())
                    assertEquals(expected, ack().put("ref", JSONObject().put(field, target.profile)).read())
                    for (value in listOf("other", "", JSONObject.NULL, 17)) {
                        assertEquals(field, SteerDelivery.Unknown, ack().put(field, value).read())
                        assertEquals(field, SteerDelivery.Unknown, ack().put("ref", JSONObject().put(field, value)).read())
                    }
                }
                val home = ack().put("profile_id", "/fixture/other")
                assertEquals(expected, home.read())
                val ref = JSONObject().put("profile_id", "/fixture/other")
                assertEquals(expected, home.put("ref", ref).read())
                ref.put("profile_id", "/fixture/default")
                assertEquals(SteerDelivery.Unknown, home.read())
                val nested = JSONObject().put("ref", JSONObject().put("bot_profile", "other"))
                assertEquals(SteerDelivery.Unknown, ack().put("ref", nested).read())
            }
        }
    }

    private enum class Change { None, BeforeSend, Revoke, ReplacedTurn, ReplacedCard, Reconnect, Rejected, MissingText, OtherBot }

    private fun exercise(change: Change) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = ChatState().apply { logged = true }
            val session =
                SessionState("chat").apply {
                    botProfile = "default"
                    sessionId = "a"
                    lastCreateKey = "original"
                }
            state.sessions[session.key] = session
            state.currentKey = session.key
            val original = QueuedPrompt("unrelated", "未选待发")
            assertTrue(session.saveComposer(ComposerQueue(listOf(original), paused = true), "原有草稿"))
            val turn = LiveTurn()
            session.live = turn
            var permitted = true
            val wire =
                AuthoritySocketFixture { method, params ->
                    assertEquals("session.steer", method)
                    assertEquals("a", params.getString("session_id"))
                    assertEquals(4, params.getInt("execution_generation"))
                    assertEquals("补充", params.getString("text"))
                    val result = queued()
                    when (change) {
                        Change.Revoke -> {
                            session.holdForAccessLoss()
                            session.live = turn
                        }
                        Change.ReplacedTurn -> session.live = LiveTurn()
                        Change.ReplacedCard -> {
                            val stage = requireNotNull(session.queue.steering)
                            val replacement = stage.copy(prompt = stage.prompt.copy(text = "新指令"))
                            session.saveComposer(session.queue.copy(steering = replacement))
                        }
                        Change.Reconnect -> turn.native?.connection = null
                        Change.Rejected -> result.put("status", "rejected").put("delivered", false)
                        Change.MissingText -> result.remove("text")
                        Change.OtherBot -> result.put("ref", JSONObject().put("bot_profile", "other"))
                        Change.None, Change.BeforeSend -> Unit
                    }
                    result
                }
            val link = wire.attach()
            try {
                turn.native =
                    NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true)).apply {
                        bind("turn", 4)
                        connection = link
                    }
                var staged = 0
                repeat(2) {
                    steerPrompt(state, session, turn, "补充", separateDraft = true, onStaged = { staged++ }) { permitted }
                }
                assertEquals(1, staged)
                if (change == Change.BeforeSend) permitted = false
                testScheduler.runCurrent()
                permitted = true
                testScheduler.runCurrent()
                assertEquals(if (change == Change.BeforeSend) 0 else 1, wire.methods.count { it == "session.steer" })
                assertEquals("原有草稿", session.input)
                assertTrue(session.queue.paused)
                assertEquals(original, session.queue.entries.last())
                if (change == Change.None) {
                    assertEquals("turn", session.messages.single().localInterjectionOf)
                    assertEquals(listOf(original), session.queue.entries)
                } else {
                    assertTrue(session.messages.isEmpty())
                    if (change == Change.ReplacedCard) {
                        assertEquals(
                            "新指令",
                            session.queue.steering
                                ?.prompt
                                ?.text,
                        )
                        assertEquals(listOf(original), session.queue.entries)
                    } else {
                        val retained = session.queue.entries.first()
                        assertEquals("补充", retained.text)
                        assertTrue(retained.separateDraft)
                        if (change == Change.BeforeSend || change == Change.Rejected) {
                            assertFalse(retained.uncertain)
                        } else {
                            assertTrue(retained.uncertain)
                        }
                    }
                }
                if (change != Change.ReplacedCard) assertNull(session.queue.steering)
            } finally {
                link.close()
                state.appScope.cancel()
                Dispatchers.resetMain()
            }
        }

    @Test fun originalReceiptAddsOneEchoWithoutConsumingTheOtherDraft() = exercise(Change.None)

    @Test fun withdrawnBeforeWriteKeepsTheSeparateTextAndDoesNotReplay() = exercise(Change.BeforeSend)

    @Test fun revokedAndRestoredGrantCannotConfirmTheOriginalRequest() = exercise(Change.Revoke)

    @Test fun aDifferentTurnCannotInheritAnEarlierSuccess() = exercise(Change.ReplacedTurn)

    @Test fun aNewStageWithTheSameIdIsNeverRemovedByALateReceipt() = exercise(Change.ReplacedCard)

    @Test fun anOldConnectionCannotConfirmAfterRebinding() = exercise(Change.Reconnect)

    @Test fun anExplicitRefusalOnlyRestoresTheOriginalText() = exercise(Change.Rejected)

    @Test fun missingTextLeavesAnUnconfirmedPausedEntry() = exercise(Change.MissingText)

    @Test fun aDifferentBotCannotConsumeTheStagedInterjection() = exercise(Change.OtherBot)
}
