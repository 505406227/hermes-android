package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeHelloTest {
    private val cursor = NativeReplayCursor("synthetic", "default", "a", "epoch", 0)
    private val ready = JSONObject().put("session_authority", true).put("resumed_handshake", true)

    private fun params(id: String = "a") = JSONObject().put("session_id", id).put("replay_epoch", "epoch").put("last_sequence", 0)

    private fun row(id: String) =
        params(
            id,
        ).put("truncated", false).put("snapshot_required", false).put("events", JSONArray())

    private fun request(id: String) = JSONObject().put("id", "q-$id").put("method", "clarify").put("params", params(id))

    private fun response(vararg rows: JSONObject) =
        JSONObject()
            .put("capabilities_result", JSONObject().put("server_requests", JSONArray()))
            .put("per_session_replay", JSONArray(rows.toList()))
            .put("open_requests", JSONArray().put(request("a")).put(request("b")))

    @Test fun firstFrameFoldsThreeCursorsAndARefusalDoesNotAffectTheOtherTwo() {
        val batch = NativeHello("synthetic", "default")
        for (id in listOf("a", "b", "gone")) batch.offer(cursor.copy(session = id)) { true }
        batch.offer(cursor.copy(account = "other", session = "invalid")) { true }
        batch.offer(cursor.copy(profile = "other", session = "wrong")) { true }
        batch.offer(cursor.copy(session = "cancelled")) { false }
        val hello = requireNotNull(batch.begin(ready))
        assertEquals(3, hello.getJSONObject("watermarks").length())
        assertEquals("epoch", hello.getJSONObject("session_epochs").getString("b"))
        assertEquals("default", hello.getJSONObject("session_profiles").getString("gone"))
        assertEquals(
            "mobile",
            hello.getJSONObject("capabilities").getJSONObject("client").getString("kind"),
        )
        assertNull(batch.begin(ready))
        batch.accept(response(row("b"), row("gone").put("error", "not_found"), row("a")))
        assertNull(batch.take(params("gone"), "epoch", 0))
        for (id in listOf("a", "b")) {
            val replay = requireNotNull(batch.take(params(id), "epoch", 0))
            assertEquals(1, replay.getJSONArray("open_requests").length())
            assertEquals(
                "q-$id",
                replay.getJSONArray("open_requests").getJSONObject(0).getString("id"),
            )
            assertNull(batch.take(params(id), "epoch", 0))
        }
    }

    @Test fun changedEpochSequenceOrAmbiguousRowsUseOrdinaryReplay() {
        val batch = NativeHello("synthetic", "default")
        for (id in listOf("a", "b", "c", "d", "e", "f")) {
            batch.offer(cursor.copy(session = id)) {
                true
            }
        }
        batch.offer(cursor.copy(session = "e", sequence = 8)) { true }
        assertFalse(requireNotNull(batch.begin(ready)).getJSONObject("watermarks").has("e"))
        batch.accept(
            response(
                row("a"),
                row("b"),
                row("c"),
                row("c"),
                row("d").put("profile", "other"),
                row("e"),
                row("f").put("truncated", true).put("snapshot_required", true),
            ),
        )
        assertNull(batch.take(params(), "new", 0))
        assertNull(batch.take(params("b"), "epoch", 8))
        for (id in listOf("c", "d", "e")) assertNull(batch.take(params(id), "epoch", 0))
        assertTrue(
            requireNotNull(batch.take(params("f"), "epoch", 0)).getBoolean("snapshot_required"),
        )
    }

    @Test fun replayWaitsForAuthenticatedResumeAndRetainsItsFilters() =
        runBlocking {
            val wire =
                AuthoritySocketFixture { method, args ->
                    assertEquals("client.hello", method)
                    assertFalse(args.has("profile"))
                    response(
                        row("a").put("events", JSONArray().put(params("other").put("type", "message.done"))),
                    )
                }
            wire.socket.hello.offer(cursor) { true }
            val handle = wire.attach(resumedHandshake = true)
            try {
                val replay = handle.call("session.events.since", params())
                assertTrue(replay.optBoolean("snapshot_required"))
                assertEquals(0, replay.getJSONArray("events").length())
                assertEquals(listOf("client.hello", "session.resume"), wire.methods)
            } finally {
                handle.close()
            }
        }

    @Test fun oldServerGetsNoNewFirstFrameAndAdvancedSnapshotFallsBack() =
        runBlocking {
            for (advertised in listOf(false, true)) {
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        if (method ==
                            "client.hello"
                        ) {
                            response(row("a").put("last_sequence", 8))
                        } else {
                            row("a")
                        }
                    }
                wire.socket.hello.offer(cursor) { true }
                val handle = wire.attach(resumedHandshake = advertised)
                try {
                    assertNotNull(handle.call("session.events.since", params()))
                    assertEquals(advertised, "client.hello" in wire.methods)
                    assertEquals("session.events.since", wire.methods.last())
                } finally {
                    handle.close()
                }
            }
        }

    @Test fun aRejectedHandshakeLeavesTheAuthorizedSessionOnItsOrdinaryReadPath() =
        runBlocking {
            for (code in listOf(-32601, -32602, 4003)) {
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        assertEquals("session.events.since", method)
                        row("a")
                    }
                wire.errorFor = { method ->
                    if (method ==
                        "client.hello"
                    ) {
                        JSONObject().put("code", code).put("message", "unsupported")
                    } else {
                        null
                    }
                }
                wire.socket.hello.offer(cursor) { true }
                val handle = wire.attach(resumedHandshake = true)
                try {
                    assertNotNull(handle.call("session.events.since", params()))
                    assertEquals(
                        listOf("client.hello", "session.resume", "session.events.since"),
                        wire.methods,
                    )
                } finally {
                    handle.close()
                }
            }
        }

    @Test fun doNotOfferUnsubmittedOrRevokedCheckpoints() {
        val chat =
            SessionState("local").apply {
                botProfile = "default"
                sessionId = "a"
            }
        val pending = NativeCheckpoint("epoch", 0, "admission")
        assertNull(chat.reconnectCursor("synthetic", pending, null))
        assertEquals(
            cursor,
            chat.reconnectCursor("synthetic", pending.copy(maybeAccepted = true), null),
        )
        chat.previewUnavailable = true
        assertNull(chat.reconnectCursor("synthetic", pending.copy(maybeAccepted = true), null))
    }
}
