package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayGroupLookupTest {
    private val room =
        HostedGroupRoom(
            "default",
            "room1",
            "private room",
            listOf(HostedGroupMember("rose"), HostedGroupMember("lily")),
            true,
            120000,
        )
    private var position: Long? = null
    private var latest = 4L
    private var allowed = true
    private val calls = mutableListOf<String>()
    private val results = mutableListOf<TaskResult>()

    private fun event(
        seq: Long,
        member: String = "rose",
        kind: String = "message.member",
    ): JSONObject {
        val actor = if (kind == "turn.failed") "gateway" else "member"
        return JSONObject()
            .put("event_id", "e$seq")
            .put("room_id", room.id)
            .put("seq", seq)
            .put("created_at", 100.0 + seq)
            .put("kind", kind)
            .put("actor", JSONObject().put("kind", actor).put("id", member))
            .put("payload", JSONObject().put("member_id", member).put("text", "private reply"))
    }

    private fun page(
        through: Long,
        vararg events: JSONObject,
    ) = JSONObject()
        .put("latest_seq", latest)
        .put("cursor", through)
        .put("has_more", through < latest)
        .put("events", JSONArray(events.toList()))

    private suspend fun scan(
        save: (TaskResult) -> Boolean = results::add,
        beforeRead: (String) -> Unit = {},
        log: (Long) -> JSONObject,
    ) = discoverRelayGroups(
        "default",
        102000,
        emptySet(),
        { allowed },
        { position },
        { key, cursor ->
            assertEquals(room.key, key)
            position = cursor
        },
        save,
    ) { method, params ->
        calls.add(method)
        beforeRead(method)
        assertTrue(NativeWorkspaceAccess.GroupLookup("default").allows(method, params))
        val raw = room.saved().put("latest_seq", latest)
        when (method) {
            "groups.capabilities" ->
                JSONObject()
                    .put("driver", true)
                    .put("methods", JSONArray(listOf("groups.list", "groups.log", "groups.state")))
            "groups.list" -> JSONObject().put("rooms", JSONArray().put(raw))
            "groups.state" -> JSONObject().put("room", raw)
            "groups.log" -> log(params.getLong("since_seq"))
            else -> error("not a read")
        }
    }

    @Test
    fun onlyAnExplicitDenialOrASpecificMissingRoomCanClearCachedGroupData() {
        val misrouted = NativeGatewayRpcException(4003, "profile_mismatch")
        val denied = NativeGatewayRpcException(4003, "permission_denied")
        val absent = NativeGatewayRpcException(4114, "not_found")
        for (roomQuery in listOf(false, true)) {
            assertFalse(misrouted.groupAccessLost(roomQuery))
            assertTrue(denied.groupAccessLost(roomQuery))
            assertEquals(roomQuery, absent.groupAccessLost(roomQuery))
            assertTrue(ApiException("", 403).groupAccessLost(roomQuery))
            assertFalse(ApiException("", 404).groupAccessLost(roomQuery))
            assertFalse(ApiException("", 503).groupAccessLost(roomQuery))
        }
    }

    @Test
    fun aMisdirectedStateOrLogCannotWithdrawPendingGroupResults() =
        runBlocking {
            for (step in listOf("groups.state", "groups.log")) {
                val wrong = NativeGatewayRpcException(4003, "profile_mismatch")
                val failure =
                    runCatching {
                        scan(beforeRead = { if (it == step) throw wrong }) { error("unexpected log") }
                    }.exceptionOrNull()
                assertTrue(failure === wrong)
                val denied = NativeGatewayRpcException(4003, "permission_denied")
                val rooms = scan(beforeRead = { if (it == step) throw denied }) { error("unexpected log") }
                assertTrue(rooms.isEmpty())
                assertTrue(position == null)
                assertTrue(results.isEmpty())
            }
        }

    @Test
    fun coldStartReadsOnlyCurrentAuthorizedEventsAndResumesFromCommittedSequence() =
        runBlocking {
            val confirmed =
                scan {
                    when (it) {
                        0L -> page(2, event(1), event(2))
                        2L -> page(4, event(3, "foreign"), event(4, kind = "turn.failed"))
                        else -> error("unexpected cursor")
                    }
                }
            assertEquals(setOf(room.key), confirmed)
            assertEquals(4L, position)
            assertEquals(listOf("e2", "e4"), results.map { it.eventId })
            assertEquals(listOf(2L, 4L), results.map { TaskResult.decode(it.json()).groupSequence })
            assertTrue(results.all { it.body.isEmpty() && it.hasLocalRelaySource })
            assertFalse(results.joinToString { it.json() }.contains("private"))
            val foreground = ResultSource(ResultKind.Group, room.profile, room.key, "e2", "user-facing title")
            assertEquals(foreground.key, results.first().key)
            latest = 5
            scan {
                assertEquals(4L, it)
                page(5, event(5))
            }
            assertEquals(5L, position)
            scan { error("nothing new") }
            assertEquals(3, calls.count { it == "groups.log" })
        }

    @Test
    fun malformedOrForeignPagesAndInterruptedPersistenceCannotAdvanceTheCursor() =
        runBlocking {
            for (bad in listOf(
                page(1, event(1).put("room_id", "foreign")),
                page(1, event(1).put("profile", "lily")),
                page(1, event(2)),
                page(1, event(1)).put("has_more", false),
                page(2, event(1), event(2).put("event_id", "e1")),
                page(2, event(1), event(2)).put("cursor", 1),
            )) {
                assertTrue(runCatching { scan { bad } }.isFailure)
                assertTrue(position == null)
                assertTrue(results.isEmpty())
            }
            assertTrue(runCatching { scan({ false }) { page(2, event(1), event(2)) } }.isFailure)
            assertTrue(position == null)
            assertTrue(
                runCatching {
                    scan {
                        allowed = false
                        page(2, event(1), event(2))
                    }
                }.isFailure,
            )
            assertTrue(position == null)
            assertTrue(results.isEmpty())
        }

    @Test
    fun groupLeaseNeverJoinsWritesOrReadsDisbandedRooms() {
        val lookup = NativeWorkspaceAccess.GroupLookup("default")
        val params = JSONObject().put("room_id", "R")
        assertTrue(lookup.allows("groups.state", params))
        for (method in listOf("groups.send", "groups.join", "groups.create", "groups.approve", "groups.disband", "session.resume")) {
            assertFalse(lookup.allows(method, params))
        }
        assertFalse(lookup.allows("groups.log", params.put("include_disbanded", true)))
        assertFalse(NativeWorkspaceAccess.GroupLookup("all").allows("groups.list", JSONObject()))
    }

    @Test
    fun explicitFailuresRemainEligibleWithoutAConnectorReplyOrBodyMatching() {
        val source = ResultSource(ResultKind.Native, "rose", "s1", "admission-A", "private conversation")
        val failed = requireNotNull(source.finish("error", "", "failed"))
        assertTrue(TaskResult.decode(failed.json()).hasLocalRelaySource)
        assertFalse(requireNotNull(source.finish("completed", "任务失败", "")).hasLocalRelaySource)
        assertTrue(requireNotNull(source.finish("failed", "partial", "")).hasLocalRelaySource)
        assertTrue(source.finish("cancelled", "", "message") == null)
    }
}
