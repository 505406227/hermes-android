package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePresenceTest {
    private val reader = MobileReader("synthetic", "default", "a")

    private fun wire(supported: Boolean) =
        AuthoritySocketFixture { method, _ ->
            when (method) {
                "client.hello" ->
                    JSONObject().put(
                        "capabilities_result",
                        JSONObject()
                            .put("server_requests", JSONArray())
                            .put("client_activity", supported),
                    )
                "session.create" ->
                    JSONObject()
                        .put(
                            "session_id",
                            "created",
                        ).put("last_sequence", 0)
                        .put("replay_epoch", "e")
                else -> JSONObject()
            }
        }

    @Test fun reportingRequiresDeclaredCapabilityAndTheExactAccountAndBot() =
        runBlocking {
            for (enabled in listOf(false, true)) {
                val wire = wire(enabled)
                val handle = wire.attach(resumedHandshake = true)
                try {
                    assertFalse(
                        wire.socket.showReading(MobileReader("other", "default", "a"), 1, 1, true),
                    )
                    assertFalse(
                        wire.socket.showReading(MobileReader("synthetic", "other", "a"), 1, 1, true),
                    )
                    assertFalse(
                        wire.socket.showReading(
                            MobileReader("synthetic", "default", "a".repeat(257)),
                            1,
                            1,
                            true,
                        ),
                    )
                    assertEquals(enabled, wire.socket.showReading(reader, 7000, 1000, false))
                    assertEquals(if (enabled) 1 else 0, wire.methods.count { it == "client.activity" })
                    if (enabled) {
                        val report = wire.frames.last().getJSONObject("params")
                        assertFalse(report.has("profile"))
                        assertEquals("a", report.getJSONArray("sessions").getString(0))
                        assertEquals("page", report.getString("basis"))
                        assertEquals(6.0, report.getDouble("idle_seconds"), 0.0)
                        assertFalse(report.getBoolean("can_alert"))
                    }
                } finally {
                    handle.close()
                }
            }
        }

    @Test fun onlyTheCurrentActivityCanWithdrawEvenAfterLosingItsConnectionGrant() =
        runBlocking {
            val wire = wire(true)
            val handle = wire.attach(resumedHandshake = true)
            try {
                assertTrue(wire.socket.showReading(reader, 5, 4, true))
                val replacement = MobileReader("synthetic", "default", "b")
                assertTrue(wire.socket.showReading(replacement, 9, 8, false))
                wire.socket.withdrawReading(reader)
                assertEquals(2, wire.methods.count { it == "client.activity" })
                wire.socket.withdrawReading(replacement)
                wire.socket.withdrawReading()
                assertEquals(3, wire.methods.count { it == "client.activity" })
                val away = wire.frames.last().getJSONObject("params")
                assertTrue(away.getBoolean("away"))
                assertFalse(away.has("can_alert"))
                assertEquals(0, away.getJSONArray("sessions").length())
            } finally {
                handle.close()
            }
        }

    @Test fun createIncludesFixedMobileAttributionOnlyWhenThisSocketAdvertisesIt() =
        runBlocking {
            for (flag in listOf(false, true)) {
                val wire = wire(true)
                if (flag) wire.extraCapabilities = listOf("session-client-v1")
                val first = wire.attach(resumedHandshake = true)
                val handle = wire.socket.acquire(receivePrompts = true)
                try {
                    handle.call("runtime.describe", JSONObject())
                    handle.call("session.create", ordinaryCreateParams(handle.contract, "request"))
                    val params = wire.frames.last().getJSONObject("params")
                    assertEquals(flag, params.has("client"))
                    if (flag) assertEquals("mobile", params.getJSONObject("client").getString("kind"))
                } finally {
                    handle.close()
                    first.close()
                }
            }
        }

    @Test
    fun readingRequiresTheOriginalPageGrantAndPhysicalTranscript() {
        fun conversation() =
            SessionState("local").apply {
                botProfile = "bot"
                sessionId = "thread"
                storedSessionId = "history"
                sourceChannel = "local"
            }
        val original = conversation()
        val lease = ReadingPage(original)
        assertTrue(lease.matches(original, visible = true))
        assertFalse(lease.matches(original, visible = false))
        assertFalse(lease.matches(conversation(), visible = true))
        val changes: List<SessionState.() -> Unit> =
            listOf(
                { hostedRoomKey = "group" },
                { botProfile = "other" },
                { sessionId = "other" },
                { storedSessionId = "other" },
                { directoryLegacy = true },
                { writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel) },
                { sourceChannel = "telegram" },
                { previewUnavailable = true },
                { stale = true },
                { placeholderSid = true },
                { holdForAccessLoss() },
            )
        for (change in changes) {
            val current = conversation()
            val before = ReadingPage(current)
            change(current)
            assertFalse(before.matches(current, visible = true))
        }
        assertFalse(MobileReader("account", "bot", "a\nb").matches("account", "bot"))
        assertFalse(MobileReader("", "bot", "a").matches("", "bot"))
        assertFalse(MobileReader("account", "", "a").matches("account", ""))
    }
}
