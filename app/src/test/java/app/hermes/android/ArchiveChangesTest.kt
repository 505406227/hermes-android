package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveChangesTest {
    private val store = ArchiveChanges()

    private fun row(
        id: String,
        bot: String = "alpha",
    ): SessionSidebarItem {
        val live = profileSessionKey(bot, "live-$id")
        val stored = profileSessionKey(bot, id)
        val entry =
            DirectorySession(live, setOf(stored), "相同标题", 1L, false, storedSessionId = stored)
        return SessionSidebarItem(
            "session:$live",
            entry.title,
            null,
            false,
            1L,
            {
                error("do not navigate")
            },
            entry,
            entry.allKnownKeys(),
            profileName = bot,
        )
    }

    private fun archive(
        id: String,
        bot: String = "alpha",
    ) = requireNotNull(store.begin(row(id, bot), ShelfAction.Archive, 1, null))

    @Test fun offlineOrDeniedShelvesAreVisibleButNeitherSwipeNorAccessibilityRunsThem() {
        val item = row("a").copy(sourceChannel = "cli")
        for (problem in listOf(
            ControlIssue.Offline,
            ControlIssue.Denied,
            ControlIssue.Unsupported,
        )) {
            val callbacks =
                SidebarMutationCallbacks(
                    onCloudArchive = { _, _ -> error("disabled") },
                    onCloudPin = { _, _ -> error("disabled") },
                    shelfIssue = { problem },
                )
            val menu = resolveSidebarRowActionPolicy(item, true, callbacks, null)
            val swipe = resolveSidebarRowSwipePolicy(item, true, callbacks, null)
            assertEquals(problem, menu.shelfIssue)
            assertTrue(swipe.showArchive)
            assertFalse(swipe.canArchive)
            assertFalse(menu.canArchive)
            assertFalse(menu.canPin)
            assertTrue(sidebarAccessibilityActionLabels(menu, false, false).isEmpty())
            assertTrue(sidebarSwipeAccessibilityActionLabels(swipe, false, false).isEmpty())
        }
    }

    @Test fun aLateRefusalCannotDisableOtherSessionsOrAnAlreadyReconnectedBot() {
        val a = archive("a")
        val b = archive("b")
        val route = store.route("alpha")
        store.restrict(a, route, ControlIssue.Unsupported)
        assertEquals(ControlIssue.Unsupported, store.restriction(a.target, 1))
        assertNull(store.restriction(a.target, 2))
        assertNull(store.restriction(b.target, 1))
        store.reconnected("alpha")
        store.restrict(a, route, ControlIssue.Denied)
        assertNull(store.restriction(a.target, 1))
        store.restrict(a, store.route("alpha"), ControlIssue.Denied)
        assertEquals(ControlIssue.Denied, store.restriction(a.target, 1))
        store.forget("alpha", "a")
        assertNull(store.restriction(a.target, 1))
        assertTrue(store.current(b))
    }

    @Test fun aMissingSessionDoesNotCountAsAnUnsupportedService() =
        runBlocking {
            suspend fun patch(code: Int) =
                SessionWriteCoordinator().runSerializedMutation<Unit>(
                    SessionWriteKey("test", "alpha", "a"),
                    true,
                    execute = {
                        throw ApiException("missing", code)
                    },
                    refreshOnce = { null },
                    missingReason = "missing",
                )
            assertTrue(patch(404) is SessionMutationOutcome.Rejected)
            assertEquals(SessionMutationOutcome.Unavailable, patch(405))
        }

    @Test fun newerTapStaysFirstEvenWithLateAcknowledgementsAndUndoTargetsTheSelectedPhysicalRow() {
        val a = archive("a")
        val b = archive("b")
        assertTrue(store.applied(b))
        val latest = store.notices.single()
        assertTrue(store.applied(a))
        assertTrue(store.notices.first() === latest)
        val undoA = requireNotNull(store.retry(store.notices.last()))
        assertEquals("a", undoA.target.id)
        assertEquals(ShelfAction.Restore, undoA.action)
        assertFalse(store.applied(a))
        assertTrue(store.applied(undoA))
        assertTrue(store.notices.single() === latest)
        assertEquals("b", latest.target.id)
    }

    @Test fun lateFailureAndDismissalCannotStealAReplacementRetry() {
        val original = archive("a")
        store.applied(original)
        val archived = store.notices.single()
        val undo = requireNotNull(store.retry(archived))
        assertNull(store.retry(archived))
        store.failed(undo, "超时")
        val problem = store.notices.single()
        val retry = requireNotNull(store.retry(problem))
        store.failed(undo, "更早的回执")
        store.remove(problem)
        assertTrue(store.current(retry))
        assertEquals(ShelfAction.Restore, retry.action)
        assertTrue(store.applied(retry))
        assertTrue(store.items.isEmpty())
    }

    @Test fun onlyAnExplicitMatchingDirectoryRowFromANewerReadCanDismissUndo() {
        val a = archive("a")
        val readBefore = store.notices
        store.applied(a)
        val active = requireNotNull(row("a").directoryEntry)
        store.reconcile("alpha", readBefore, listOf(active))
        store.reconcile("alpha", store.notices, emptyList())
        store.reconcile("beta", store.notices, listOf(active))
        assertTrue(store.notices.single().undo)
        store.reconcile("alpha", store.notices, listOf(active))
        assertTrue(store.notices.isEmpty())
    }

    @Test fun sameTitleUnderDifferentBotsCannotRedirectAndPermissionLossDiscardsInflightAction() {
        val a = archive("same")
        val b = archive("same", "beta")
        store.forget("alpha")
        assertFalse(store.applied(a))
        assertTrue(store.applied(b))
        val beta = store.notices.single()
        val reader =
            SessionState("chat").apply {
                sessionId = "same"
                botProfile = "alpha"
            }
        assertFalse(beta.names(reader))
        reader.botProfile = "beta"
        assertTrue(beta.names(reader))
        store.forget("beta", "live-same")
        assertNull(store.retry(beta))
        assertNull(ArchiveTarget.from(row("same").copy(profileName = "beta")))
    }

    @Test fun groupUndoKeepsPreviousLocalPinAndDoesNotConsumePrivateChanges() {
        val room = HostedGroupRoom("alpha", "a", "相同标题", emptyList(), true, 1)
        val group =
            SessionSidebarItem(room.key, room.name, null, false, 1, {}, profileName = room.profile)
        val action = requireNotNull(store.begin(group, ShelfAction.Archive, 3, SessionShelf.Pinned))
        store.applied(action)
        store.forget("alpha")
        val undo = requireNotNull(store.retry(store.notices.single()))
        assertTrue(undo.target.group)
        assertEquals(SessionShelf.Pinned, undo.previous)
        assertEquals(room.key, undo.target.id)
        assertNull(ArchiveTarget.from(group.copy(profileName = "beta")))
    }

    @Test fun boundedHistoryRetainsOnlyMostRecentCompletedEntries() {
        val oldest = archive("old")
        for (i in 1..12) assertTrue(store.applied(archive("item-$i")))
        assertTrue(store.applied(oldest))
        assertEquals((12 downTo 5).map { "item-$it" }, store.notices.map { it.target.id })
    }
}
