package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMenuTargetTest {
    private val root = profileSessionKey("alpha", "root")
    private val tip = profileSessionKey("alpha", "tip")
    private val prior = profileSessionKey("alpha", "prior")
    private val entry =
        DirectorySession(
            sessionId = root,
            aliases = setOf(root, tip),
            storedSessionId = tip,
            deletionLineage = setOf(prior),
            title = "会话标题",
            running = false,
            startedAt = 1L,
            source = "gateway",
        )
    private val row =
        SessionSidebarItem(
            key = "session:$root",
            title = entry.title,
            status = null,
            selected = true,
            lastActiveAt = 2L,
            onSelect = { error("No navigation") },
            directoryEntry = entry,
            sessionIds = setOf(root, tip),
            profileName = "alpha",
            sourceChannel = "gateway",
        )
    private val writes = mutableListOf<Pair<SessionSidebarItem, ShelfAction>>()
    private val callbacks =
        SidebarMutationCallbacks(
            onCloudPin = { item, pinned -> writes.add(item to if (pinned) ShelfAction.Pin else ShelfAction.Unpin) },
            onCloudArchive = { item, archived -> writes.add(item to if (archived) ShelfAction.Archive else ShelfAction.Restore) },
        )

    @Test
    fun theSameLocalKeyDoesNotAuthorizeAReboundSessionOrAReadOnlyArchive() {
        val session = SessionState("open")
        val initial = session.accessRevision
        assertTrue(session.matchesChatMenu(session, initial))
        assertFalse(session.matchesChatMenu(SessionState("open"), initial))
        session.directoryViewOnly = true
        assertFalse(session.matchesChatMenu(session, initial))
        session.directoryViewOnly = false
        session.directoryLegacy = true
        assertFalse(session.matchesChatMenu(session, initial))
        session.directoryLegacy = false
        session.holdForAccessLoss()
        assertEquals(initial + 1L, session.accessRevision)
        assertFalse(session.matchesChatMenu(session, initial))
        assertTrue(session.matchesChatMenu(session, session.accessRevision))
    }

    @Test
    fun anOpeningCannotAcquireAnUnrelatedTargetOrMoveToANewPhysicalTip() {
        val shown = ChatMenuTarget(row, null)
        assertEquals("alpha" to "tip", shown.physical)
        assertFalse(ChatMenuTarget(null, null).accepts(row))
        assertFalse(ChatMenuTarget(row.copy(key = "local:unsent"), null).accepts(row))
        assertFalse(ChatMenuTarget(row.copy(key = "group:other"), null).accepts(row))
        for (other in listOf(
            null,
            row.copy(selected = false),
            row.copy(profileName = "beta"),
            row.copy(sourceChannel = "telegram"),
            row.copy(directoryEntry = entry.copy(storedSessionId = root)),
            row.copy(directoryEntry = null, sessionIds = emptySet()),
        )) {
            assertFalse(shown.accepts(other))
            for (action in ShelfAction.entries) assertFalse(shown.applyShelf(action, other, null, callbacks))
        }
        assertTrue(writes.isEmpty())
    }

    @Test
    fun losingAnAliasInvalidatesOnlyTheAssociatedOpeningEvenAfterRegrant() {
        val revocations = DeliveryRevocations()

        fun open() =
            ChatMenuTarget(row) { name, keys ->
                assertEquals("alpha", name)
                assertEquals(setOf(root, tip, prior), keys)
                revocations.capture(name, keys.mapTo(mutableSetOf()) { it.rawSessionId() })
            }

        for (id in listOf("root", "tip", "prior")) {
            val original = open()
            revocations.revoke("beta", id)
            revocations.revoke("alpha", "other")
            assertTrue(original.accepts(row))
            revocations.revoke("alpha", id)
            assertFalse(original.applyShelf(ShelfAction.Pin, row, null, callbacks))
            assertTrue(open().accepts(row))
        }
        assertTrue(writes.isEmpty())
    }

    @Test
    fun theActionIsNeverInvertedOrRepeatedWhenCloudOrLocalShelfChanges() {
        val shown = ChatMenuTarget(row, null)
        for (cloud in listOf(true, false)) {
            for (shelf in SessionShelf.entries) {
                val local = shelf.takeUnless { cloud }
                val pinned = shelf == SessionShelf.Pinned
                val item = row.copy(cloudArchived = cloud && !pinned, cloudPinned = cloud && pinned)
                assertFalse(shown.applyShelf(ShelfAction.Pin, item, local, callbacks))
                if (pinned) {
                    assertTrue(shown.applyShelf(ShelfAction.Unpin, item, local, callbacks))
                    assertFalse(shown.applyShelf(ShelfAction.Restore, item, local, callbacks))
                } else {
                    assertFalse(shown.applyShelf(ShelfAction.Unpin, item, local, callbacks))
                    assertFalse(shown.applyShelf(ShelfAction.Archive, item, local, callbacks))
                    assertTrue(shown.applyShelf(ShelfAction.Restore, item, local, callbacks))
                }
            }
        }
        assertEquals(listOf(ShelfAction.Unpin, ShelfAction.Restore, ShelfAction.Unpin, ShelfAction.Restore), writes.map { it.second })
    }

    @Test
    fun statusRefreshUsesTheLatestRowWithoutSwitchingIdentity() {
        val shown = ChatMenuTarget(row, null)
        val refreshed = row.copy(lastActiveAt = 42L, directoryEntry = entry.copy(unread = true))
        assertTrue(shown.applyShelf(ShelfAction.Pin, refreshed, null, callbacks))
        assertTrue(shown.applyShelf(ShelfAction.Archive, refreshed, null, callbacks))
        assertEquals(listOf(refreshed to ShelfAction.Pin, refreshed to ShelfAction.Archive), writes)
    }

    @Test
    fun livePolicyAndMissingActionsStillPreventWrites() {
        val shown = ChatMenuTarget(row, null)
        val restricted = callbacks.copy(shelfIssue = { ControlIssue.Offline })
        for (action in ShelfAction.entries) {
            val item = row.copy(cloudArchived = action == ShelfAction.Restore, cloudPinned = action == ShelfAction.Unpin)
            assertFalse(shown.applyShelf(action, item, null, restricted))
            assertFalse(shown.applyShelf(action, item, null, SidebarMutationCallbacks()))
        }
        assertTrue(writes.isEmpty())
    }
}
