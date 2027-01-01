package app.hermes.android

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.LocalHermesReducedMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class GroupReplyDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun aMisdirectedRefreshKeepsTheRoomHistoryAndReceiptUntilAnExplicitDenial() =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val owner = "group-read-${UUID.randomUUID()}"
            val room = HostedGroupRoom("host", "sample", "群", listOf(HostedGroupMember("alpha")), true, 1000)
            val event = HostedGroupEvent(1, "e1", "alpha", "alpha", "合成正文", false, "thread", emptyList(), memberReply = true)
            val snapshots = HostedGroupSnapshots(app, owner)
            snapshots.initialize(emptyList())
            snapshots.saveRooms(room.profile, listOf(room))
            snapshots.saveHistory(room, groupHistorySnapshot(room, HostedGroupHistory(cursor = 1, events = listOf(event))))
            var failure = NativeGatewayRpcException(4003, "profile_mismatch")
            val groups = HostedGroups(app, owner) { throw failure }
            val inbox = groups.resultInbox
            try {
                val source = ResultSource(ResultKind.Group, room.profile, room.key, event.id, room.name)
                val receipt = TaskResult(source, 1000, "已完成", "", eventId = event.id, groupSequence = event.seq)
                inbox.publish(receipt)
                val granted = groups.captureNoticeRoom(source)
                for (ids in listOf(emptySet<String>(), setOf(room.id))) {
                    val caught = runCatching { groups.refreshRooms(room.profile, ids) }.exceptionOrNull()
                    assertTrue(caught === failure)
                    assertTrue(granted())
                    assertEquals(room.key, groups.noticeRoom(source)?.key)
                    val history = requireNotNull(snapshots.history(room)).history
                    val entries = inbox.state.value.entries
                    assertEquals(event.text, history.events.single().text)
                    assertEquals(listOf(receipt), entries)
                }
                failure = NativeGatewayRpcException(4003, "permission_denied")
                val refused = runCatching { groups.refreshRooms(room.profile) }.exceptionOrNull()
                assertTrue(refused === failure)
                assertFalse(granted())
                assertNull(snapshots.history(room))
                assertEquals(emptyList<TaskResult>(), inbox.state.value.entries)
                assertTrue(groups.rooms.isEmpty())
            } finally {
                groups.close()
                inbox.clear()
                inbox.deactivate()
                snapshots.clear()
            }
        }

    private suspend fun withVisibleRoom(test: suspend (HostedGroups, HostedGroupSnapshots, HostedGroupRoom, TaskResult) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "group-removal-${UUID.randomUUID()}"
        val room = HostedGroupRoom("host", "target", "群", listOf(HostedGroupMember("alpha")), true, 1000, revision = 1)
        val other = room.copy(profile = "other")
        val event = HostedGroupEvent(1, "e1", "alpha", "alpha", "合成正文", false, "thread", emptyList(), memberReply = true)
        val snapshots = HostedGroupSnapshots(app, owner)
        snapshots.initialize(emptyList())
        snapshots.saveRooms(room.profile, listOf(room, room.copy(id = "sibling")))
        snapshots.saveRooms(other.profile, listOf(other))
        snapshots.saveHistory(room, groupHistorySnapshot(room, HostedGroupHistory(cursor = 1, events = listOf(event))))
        val groups = HostedGroups(app, owner) { error("Unexpected gateway") }
        val inbox = groups.resultInbox
        try {
            val source = ResultSource(ResultKind.Group, room.profile, room.key, event.id, room.name)
            val receipt = TaskResult(source, 1000, "已完成", event.text, eventId = event.id, groupSequence = event.seq)
            inbox.publish(receipt)
            test(groups, snapshots, room, receipt)
        } finally {
            groups.close()
            inbox.clear()
            inbox.deactivate()
            snapshots.clear()
        }
    }

    private fun tombstone(room: HostedGroupRoom) =
        JSONObject().put("room", room.copy(updatedAt = 2000, revision = 2).saved().put("disbanded_at", 2.0))

    private fun activeRoom(room: HostedGroupRoom): GroupRpc =
        { method, params ->
            when (method) {
                "groups.state" -> JSONObject().put("room", room.copy(id = params.getString("room_id")).saved())
                "groups.log" -> JSONObject().put("events", JSONArray()).put("cursor", params.getLong("since_seq")).put("has_more", false)
                else -> error("Unexpected method")
            }
        }

    @Test
    fun aDisbandedRoomInvalidatesItsDialogAndLateFullListingWithoutTouchingOtherRooms() =
        runBlocking {
            withVisibleRoom { groups, snapshots, room, receipt ->
                val others = groups.rooms.map { it.key }.toSet() - room.key
                val read = groups.captureRoomRead(room)
                val dialog = NoticeOpenings {}
                dialog.begin(groups.captureNoticeRoom(receipt.source))
                val pending = CompletableDeferred<JSONObject>()
                val page = JSONArray(groups.rooms.filter { it.profile == room.profile }.map { it.saved() })
                val full =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        groups.refreshDirectory(room.profile, null) { method, params ->
                            if (method == "groups.list") pending.await() else activeRoom(room)(method, params)
                        }
                    }
                val invalid = NativeGatewayRpcException(-32602, "invalid_params")
                val readState: GroupRpc = { method, params ->
                    assertEquals("groups.state", method)
                    if (!params.optBoolean("include_disbanded")) throw invalid
                    tombstone(room)
                }
                val caught = runCatching { groups.refreshHistory(room, readState, warm = false) }.exceptionOrNull()
                assertTrue(caught === invalid)
                assertFalse(dialog.permitted())
                assertFalse(read())
                pending.complete(JSONObject().put("rooms", page).put("next_offset", JSONObject.NULL))
                full.await()
                assertEquals(others, groups.rooms.map { it.key }.toSet())
                assertFalse(groups.canReadRoom(room))
                assertNull(snapshots.history(room))
                assertTrue(
                    groups.resultInbox.state.value.entries
                        .isEmpty(),
                )
            }
        }

    @Test
    fun aMissingRoomOnlySuspendsAccessAndCannotMarkTheRetainedReceiptRead() =
        runBlocking {
            withVisibleRoom { groups, snapshots, room, receipt ->
                val read = groups.captureRoomRead(room)
                val granted = groups.captureNoticeRoom(receipt.source)
                val invalid = NativeGatewayRpcException(-32602, "invalid_params")
                val absent: GroupRpc = { method, _ ->
                    if (method == "groups.state") throw invalid
                    assertEquals("groups.list", method)
                    JSONObject().put("rooms", JSONArray()).put("next_offset", JSONObject.NULL)
                }
                assertTrue(runCatching { groups.refreshHistory(room, absent, warm = true) }.exceptionOrNull() === invalid)
                assertFalse(granted())
                assertFalse(read())
                assertFalse(groups.canReadRoom(room))
                assertEquals(2, groups.rooms.size)
                assertTrue(snapshots.history(room) != null)
                assertEquals(
                    receipt,
                    groups.resultInbox.state.value.entries
                        .single(),
                )
                val page = JSONArray().put(room.saved()).put(room.copy(id = "sibling").saved())
                groups.refreshDirectory(room.profile, null) { method, params ->
                    if (method == "groups.list") {
                        JSONObject().put("rooms", page).put("next_offset", JSONObject.NULL)
                    } else {
                        activeRoom(room)(method, params)
                    }
                }
                assertTrue(groups.canReadRoom(room))
                assertFalse(granted())
                assertFalse(read())
                assertTrue(
                    groups.resultInbox.state.value.entries
                        .single()
                        .unread,
                )
            }
        }

    @Test
    fun anOlderOrCancelledRecheckCannotRemoveANewerVisibleRoom() =
        runBlocking {
            withVisibleRoom { groups, snapshots, room, receipt ->
                val granted = groups.captureNoticeRoom(receipt.source)
                for (cancel in listOf(true, false)) {
                    val delayed = CompletableDeferred<JSONObject>()
                    val invalid = NativeGatewayRpcException(-32602, "invalid_params")
                    val slow: GroupRpc = { _, params ->
                        if (!params.optBoolean("include_disbanded")) throw invalid
                        delayed.await()
                    }
                    val refresh =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            runCatching { groups.refreshHistory(room, slow, warm = false) }.exceptionOrNull()
                        }
                    assertFalse(refresh.isCompleted)
                    if (cancel) {
                        refresh.cancel()
                        refresh.join()
                    } else {
                        val newer = room.copy(updatedAt = 3000, revision = 3)
                        assertTrue(groups.refreshHistory(room, activeRoom(newer), warm = false) != null)
                    }
                    delayed.complete(tombstone(room))
                    if (!cancel) assertTrue(refresh.await() === invalid)
                    assertTrue(granted())
                    assertTrue(groups.canReadRoom(room))
                    assertTrue(snapshots.history(room) != null)
                    assertEquals(
                        receipt,
                        groups.resultInbox.state.value.entries
                            .single(),
                    )
                }
            }
        }

    @Test
    fun failingTheSeatLookupDoesNotCreateAnUnconfirmedMessage() =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val owner = "group-preflight-${UUID.randomUUID()}"
            var attempts = 0
            val groups =
                HostedGroups(app, owner) {
                    attempts++
                    throw ApiException("sensitive", maybeAccepted = true)
                }
            val room = HostedGroupRoom("host", "example", "讨论", listOf(HostedGroupMember("alpha")), true, 0)
            try {
                groups.bind(room.key, room)
                val attempt = GroupSendAttempt()
                val failure =
                    runCatching {
                        groups.send(room.key, "hello", emptyList(), attempt)
                    }.exceptionOrNull() as ApiException
                assertEquals(1, attempts)
                assertNull(groups.pending(room))
                assertTrue(attempt.notice(failure, emptyList()).contains("未发送"))
            } finally {
                groups.close()
                groups.resultInbox.deactivate()
                app
                    .accountPreferences("groups", owner)
                    .edit()
                    .clear()
                    .commit()
            }
        }

    @Test
    fun onlyTheNewTailPlaysInOrderAndReducedMotionFinishesIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val groups = HostedGroups(context, "group-reveal-${UUID.randomUUID()}") { error("No gateway expected") }
        val writer = HostedGroupMember("member-1", "seat-1", "writer", "撰稿")
        val reviewer = HostedGroupMember("member-2", "seat-2", "review", "复核")
        val room = HostedGroupRoom("host", "example", "编辑群", listOf(writer, reviewer), true, 0)

        fun reply(
            id: Long,
            author: HostedGroupMember,
            body: String,
        ) = HostedGroupEvent(id, "message-$id", author.id, author.label, body, false, "thread", emptyList(), memberReply = true)
        val old = reply(1, writer, "昨晚整理了三条路线")
        val first = reply(2, reviewer, "第一条路线从海边出发，沿着海岸线向南走，傍晚会经过旧码头。")
        val second = reply(3, writer, "第二条路线从山脚出发，沿石阶上到山顶，可以看见远处的灯塔。")
        val history = mutableStateOf(HostedGroupHistory(cursor = 1, events = listOf(old)))
        val reduced = mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                HermesTheme {
                    CompositionLocalProvider(LocalHermesReducedMotion provides reduced.value) {
                        GroupMessageList(
                            LocalPalette.current,
                            groups,
                            room,
                            history.value,
                            Modifier.fillMaxSize(),
                            emptyMap(),
                            {},
                            null,
                            null,
                            null,
                            synced = true,
                        )
                    }
                }
            }
            ui.mainClock.advanceTimeBy(96)
            ui.onNodeWithText(old.text).assertIsDisplayed()
            ui.runOnIdle { history.value = HostedGroupHistory(cursor = 3, events = listOf(old, first, second)) }
            ui.mainClock.advanceTimeBy(280)
            ui.onNodeWithText("第一条", substring = true).assertIsDisplayed()
            ui.onNodeWithText(first.text).assertDoesNotExist()
            ui.onNodeWithText("第二条", substring = true).assertDoesNotExist()
            val refreshed = first.copy(text = first.text + "好。")
            ui.runOnIdle { history.value = history.value.copy(events = listOf(old, refreshed, second)) }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithText("第一条", substring = true).assertIsDisplayed()
            ui.onNodeWithText(refreshed.text).assertDoesNotExist()
            ui.mainClock.advanceTimeBy(800)
            ui.onNodeWithText(refreshed.text).assertIsDisplayed()
            ui.onNodeWithText("第二条", substring = true).assertIsDisplayed()
            ui.onNodeWithText(second.text).assertDoesNotExist()
            ui.runOnIdle { reduced.value = true }
            ui.mainClock.advanceTimeBy(48)
            ui.onNodeWithText(second.text).assertIsDisplayed()
            ui.runOnIdle { reduced.value = false }
            ui.mainClock.advanceTimeBy(48)
            ui.onNodeWithText(second.text).assertIsDisplayed()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test
    fun concurrentAutoAndManualRefreshRoomsIssueOneGroupListRpc() =
        runBlocking {
            withVisibleRoom { groups, _, room, _ ->
                val listCalls = AtomicInteger(0)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<JSONObject>()
                val page = JSONArray(groups.rooms.filter { it.profile == room.profile }.map { it.saved() })
                val fakeRead: suspend (Boolean, suspend (GroupRpc) -> Unit) -> Unit = { _, block ->
                    block { method, params ->
                        if (method == "groups.list") {
                            listCalls.incrementAndGet()
                            started.complete(Unit)
                            release.await()
                        } else {
                            activeRoom(room)(method, params)
                        }
                    }
                }
                val auto =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        groups.refreshRoomsWithRead(room.profile, manual = false, read = fakeRead)
                    }
                withTimeout(5_000L) { started.await() }
                val manual =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        groups.refreshRoomsWithRead(room.profile, manual = true, read = fakeRead)
                    }
                release.complete(JSONObject().put("rooms", page).put("next_offset", JSONObject.NULL))
                auto.await()
                manual.await()
                assertEquals(1, listCalls.get())
            }
        }

    @Test
    fun cancellingOneRefreshRoomsCallerDoesNotCancelSharedGroupList() =
        runBlocking {
            withVisibleRoom { groups, _, room, _ ->
                val listCalls = AtomicInteger(0)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<JSONObject>()
                val page = JSONArray(groups.rooms.filter { it.profile == room.profile }.map { it.saved() })
                val fakeRead: suspend (Boolean, suspend (GroupRpc) -> Unit) -> Unit = { _, block ->
                    block { method, params ->
                        if (method == "groups.list") {
                            listCalls.incrementAndGet()
                            started.complete(Unit)
                            release.await()
                        } else {
                            activeRoom(room)(method, params)
                        }
                    }
                }
                val callerA =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        groups.refreshRoomsWithRead(room.profile, manual = false, read = fakeRead)
                    }
                withTimeout(5_000L) { started.await() }
                val callerB =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        groups.refreshRoomsWithRead(room.profile, manual = false, read = fakeRead)
                    }
                callerA.cancel()
                assertTrue(runCatching { callerA.await() }.exceptionOrNull() is CancellationException)
                release.complete(JSONObject().put("rooms", page).put("next_offset", JSONObject.NULL))
                callerB.await()
                assertEquals(1, listCalls.get())
            }
        }

    @Test
    fun retainProfilesCancelsInFlightRoomListAndPreventsV2FromJoiningV1() =
        runBlocking {
            withVisibleRoom { groups, _, room, _ ->
                val listCalls = AtomicInteger(0)
                val firstStarted = CompletableDeferred<Unit>()
                val firstCancelled = CompletableDeferred<Unit>()
                val firstGate = CompletableDeferred<JSONObject>()
                val secondGate = CompletableDeferred<JSONObject>()
                val page = JSONArray(groups.rooms.filter { it.profile == room.profile }.map { it.saved() })
                val fakeRead: suspend (Boolean, suspend (GroupRpc) -> Unit) -> Unit = { _, block ->
                    val callIndex = listCalls.incrementAndGet()
                    block { method, params ->
                        if (method == "groups.list") {
                            if (callIndex == 1) {
                                firstStarted.complete(Unit)
                                try {
                                    firstGate.await()
                                } catch (cancelled: CancellationException) {
                                    firstCancelled.complete(Unit)
                                    throw cancelled
                                }
                            } else {
                                secondGate.await()
                            }
                        } else {
                            activeRoom(room)(method, params)
                        }
                    }
                }

                supervisorScope {
                    val v1 =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            groups.refreshRoomsWithRead(room.profile, manual = true, read = fakeRead)
                        }
                    withTimeout(5_000L) { firstStarted.await() }
                    groups.retainProfiles(emptySet())
                    withTimeout(5_000L) { firstCancelled.await() }
                    val v1Error = runCatching { v1.await() }.exceptionOrNull()
                    assertTrue(v1Error is NativeGatewayRpcException && v1Error.groupAccessLost())
                }

                groups.retainProfiles(setOf(room.profile))
                val v2 =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        groups.refreshRoomsWithRead(room.profile, manual = true, read = fakeRead)
                    }
                secondGate.complete(JSONObject().put("rooms", page).put("next_offset", JSONObject.NULL))
                v2.await()
                assertEquals(2, listCalls.get())
            }
        }

    @Test
    fun deferredAutoPollDoesNotStarveConcurrentManualRefreshRooms() =
        runBlocking {
            withVisibleRoom { groups, _, room, _ ->
                val modes = Collections.synchronizedList(mutableListOf<Boolean>())
                val autoStarted = CompletableDeferred<Unit>()
                val autoGate = CompletableDeferred<Unit>()
                val page = JSONArray(groups.rooms.filter { it.profile == room.profile }.map { it.saved() })
                val fakeRead: suspend (Boolean, suspend (GroupRpc) -> Unit) -> Unit = { manual, block ->
                    modes += manual
                    if (!manual) {
                        autoStarted.complete(Unit)
                        autoGate.await()
                        throw ServiceReadDeferred(ServiceIssue.RATE_LIMITED, null)
                    }
                    block { method, params ->
                        if (method == "groups.list") {
                            JSONObject().put("rooms", page).put("next_offset", JSONObject.NULL)
                        } else {
                            activeRoom(room)(method, params)
                        }
                    }
                }

                supervisorScope {
                    val auto =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            groups.refreshRoomsWithRead(room.profile, manual = false, read = fakeRead)
                        }
                    withTimeout(5_000L) { autoStarted.await() }
                    val manual =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            groups.refreshRoomsWithRead(room.profile, manual = true, read = fakeRead)
                        }
                    autoGate.complete(Unit)
                    assertTrue(runCatching { auto.await() }.exceptionOrNull() is ServiceReadDeferred)
                    manual.await()
                }
                assertEquals(listOf(false, true), modes)
            }
        }

    @Test
    fun roomIdsRefreshStaysIndependentOfInFlightRoomLists() =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val owner = "group-room-ids-${UUID.randomUUID()}"
            val room = HostedGroupRoom("host", "target", "群", listOf(HostedGroupMember("alpha")), true, 1000, revision = 1)
            val sentinel = IllegalStateException("room-ids-gateway-hit")
            val snapshots = HostedGroupSnapshots(app, owner)
            snapshots.initialize(emptyList())
            snapshots.saveRooms(room.profile, listOf(room))
            val groups = HostedGroups(app, owner) { throw sentinel }
            try {
                val listCalls = AtomicInteger(0)
                val listStarted = CompletableDeferred<Unit>()
                val listGate = CompletableDeferred<JSONObject>()
                val page = JSONArray().put(room.saved())
                val listJob =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        groups.refreshRoomsWithRead(room.profile, manual = false) { _, block ->
                            block { method, params ->
                                if (method == "groups.list") {
                                    listCalls.incrementAndGet()
                                    listStarted.complete(Unit)
                                    listGate.await()
                                } else {
                                    activeRoom(room)(method, params)
                                }
                            }
                        }
                    }
                withTimeout(5_000L) { listStarted.await() }
                val roomIdsJob =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            groups.refreshRooms(room.profile, setOf(room.id), manual = true)
                        }.exceptionOrNull()
                    }
                assertFalse(roomIdsJob.isCompleted)
                listGate.complete(JSONObject().put("rooms", page).put("next_offset", JSONObject.NULL))
                listJob.await()
                assertTrue(roomIdsJob.await() === sentinel)
                assertEquals(1, listCalls.get())
            } finally {
                groups.close()
                groups.resultInbox.clear()
                groups.resultInbox.deactivate()
                snapshots.clear()
            }
        }
}
