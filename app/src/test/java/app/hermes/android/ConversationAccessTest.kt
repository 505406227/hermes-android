package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationAccessTest {
    private val source =
        ResultSource(ResultKind.Native, "alpha", "live", "first", "同名", storedId = "stored")
    private val result = TaskResult(source, 1L, "完成", "相同正文")
    private val live = profileSessionKey("alpha", "live")
    private val stored = profileSessionKey("alpha", "stored")
    private val entry =
        DirectorySession(live, setOf(stored), "同名", 1L, false, storedSessionId = stored)
    private val session =
        SessionState("a").apply {
            botProfile = "alpha"
            sessionId = "live"
            storedSessionId = "stored"
        }

    @Test fun denyingOnlyDirectoryHidesPrivateListingWithoutRevokingDirectOrGroupAccess() {
        val denied = setOf("alpha")

        fun ResultSource.visible() = canListInInbox(denied::contains) { _, _ -> false }
        assertFalse(source.visible())
        assertTrue(source.copy(profile = "beta").visible())
        assertTrue(source.copy(kind = ResultKind.Group).visible())
        assertTrue(source.copy(kind = ResultKind.Schedule).visible())
        assertFalse(source.copy(profile = null).visible())
        assertTrue(source.belongsToSession(live))
        assertFalse(session.previewUnavailable)
    }

    @Test fun eitherPhysicalIdentityBeingDeniedBlocksListingForThisBot() {
        for (denied in listOf(live, stored)) {
            fun ResultSource.visible() =
                canListInInbox({ false }) { bot, id ->
                    profileSessionKey(bot, id) ==
                        denied
                }
            assertFalse(source.visible())
            assertTrue(source.copy(profile = "beta").visible())
        }
    }

    @Test fun snapshotUsesAdmissionAndOwnerBeforeNavigationAndExcludesLaterArrival() {
        val seen = result.copy(source = source.copy(task = "already"), unread = false)
        val otherBot = result.copy(source = source.copy(profile = "beta"))
        val otherRoom = result.copy(source = source.copy(owner = "other", storedId = "other"))
        val sameHistory = result.copy(source = source.copy(owner = "alias", task = "second"))
        val arrivals = mutableListOf(result, seen, otherBot, otherRoom, sameHistory)
        val snapshot =
            privateEntrySnapshot(session, entry, arrivals, { it == "lineage:$live" }, { false })
        arrivals.add(result.copy(source = source.copy(task = "after")))
        assertEquals(setOf(result.key, sameHistory.key), snapshot.results)
        assertEquals(setOf("lineage:$live"), snapshot.marks)
        assertEquals(3, snapshot.count)
        assertEquals(
            snapshot.results,
            privateEntrySnapshot(null, entry, arrivals.dropLast(1), {
                false
            }, { false }).results,
        )
        session.previewUnavailable = true
        assertEquals(
            UnreadSnapshot(),
            privateEntrySnapshot(session, entry, arrivals, {
                true
            }, { false }),
        )
    }

    @Test fun staleNavigationCannotConsumeAnotherSessionOrBot() {
        val item =
            SessionSidebarItem("session:$live", "", null, false, 1L, {}, entry, setOf(live, stored))
        val row = MessageFeedRow(item, MessageSummary("", 1L, 0, MessageStatus.Idle), null)
        assertTrue(row.namesDestination(session))
        session.botProfile = "beta"
        assertFalse(row.namesDestination(session))
        assertEquals(
            UnreadSnapshot(),
            privateEntrySnapshot(session, entry, listOf(result), {
                true
            }, { false }),
        )
        session.botProfile = "alpha"
        session.hostedRoomKey = "group"
        assertFalse(row.namesDestination(session))
    }

    @Test fun groupEntryUsesRoomProfileAndEventIdentities() {
        val room = HostedGroupRoom("alpha", "same", "同名", emptyList(), true, 1L)
        val group = source.copy(kind = ResultKind.Group, owner = room.key)
        val delivered = result.copy(source = group, eventId = "event")
        val anotherBot = delivered.copy(source = group.copy(profile = "beta"))
        val snapshot =
            groupEntrySnapshot(room, HostedGroupHistory(), listOf(result, delivered, anotherBot), {
                true
            }, { false })
        assertEquals(setOf(delivered.key), snapshot.results)
        assertEquals(setOf(room.key), snapshot.marks)
    }
}
