package app.hermes.android

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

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
        fun reply(id: Long, author: HostedGroupMember, body: String) =
            HostedGroupEvent(id, "message-$id", author.id, author.label, body, false, "thread", emptyList(), memberReply = true)
        val old = reply(1, writer, "昨晚整理了三条路线")
        val first = reply(2, reviewer, "第一条路线从海边出发，沿着海岸线向南走，傍晚会经过旧码头。")
        val second = reply(3, writer, "第二条路线从山脚出发，沿石阶上到山顶，可以看见远处的灯塔。")
        val history = mutableStateOf(HostedGroupHistory(cursor = 1, events = listOf(old)))
        val reduced = mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                HermesTheme {
                    CompositionLocalProvider(LocalReduceMotion provides reduced.value) {
                        GroupMessageList(
                            LocalPalette.current, groups, room, history.value, Modifier.fillMaxSize(), emptyMap(), {},
                            null, null, null, synced = true,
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
}
