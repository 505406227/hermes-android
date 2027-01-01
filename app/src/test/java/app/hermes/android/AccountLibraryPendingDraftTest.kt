package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountLibraryPendingDraftTest {
    private fun makeArtifact(
        id: String,
        profile: String = "alpha",
        sessionId: String = "sid-1",
    ) = SafeLibraryArtifact(
        id = id,
        kind = LibraryArtifactKind.TEXT,
        title = "Note $id",
        subtitle = "txt",
        sessionId = sessionId,
        profile = profile,
        sessionTitle = "Chat",
        payloadText = "Body $id",
        timestampMs = 1_000L,
    )

    private fun makeActions(
        owner: String = "acct-1",
        canRead: (SafeLibraryArtifact) -> Boolean = { true },
    ) = LibraryActions(
        owner = owner,
        canRead = canRead,
        jump = {},
        setKept = { _, _ -> false },
        dismiss = { false },
        undo = { false },
        downloadable = { false },
        download = { byteArrayOf() },
        capture = { _, _ -> { true } },
    )

    private fun makeDraft(
        item: SafeLibraryArtifact,
        actions: LibraryActions,
    ) = LibraryDraft(item, requireNotNull(item.transferContent()), actions)

    @Test
    fun requestForwardRejectsUnreadableSourceWithoutOverwritingActiveDraft() {
        val firstItem = makeArtifact("first")
        val secondItem = makeArtifact("second")
        val unreadable = makeArtifact("revoked")
        val actions = makeActions { it === firstItem || it === secondItem }
        val state = LibraryPendingDraftState(actions.canRead)

        assertFalse(state.hasPendingDraft)
        assertFalse(state.requestForward(makeDraft(unreadable, makeActions())))
        assertNull(state.pendingDraft)
        assertFalse(state.hasPendingDraft)

        val first = makeDraft(firstItem, actions)
        assertTrue(state.requestForward(first))
        assertTrue(state.hasPendingDraft)
        assertSame(first, state.pendingDraft)

        assertFalse(state.requestForward(makeDraft(unreadable, makeActions())))
        assertSame(first, state.pendingDraft)
    }

    @Test
    fun clearPendingDraftUsesReferenceIdentitySoNewerDraftSurvives() {
        val item = makeArtifact("same")
        val actions = makeActions()
        val state = LibraryPendingDraftState(actions.canRead)
        val first = makeDraft(item, actions)
        val second = makeDraft(item, actions)

        assertTrue(state.requestForward(first))
        assertTrue(state.requestForward(second))
        assertSame(second, state.pendingDraft)

        state.clearPendingDraft(first)
        assertSame(second, state.pendingDraft)
        assertTrue(state.hasPendingDraft)

        state.clearPendingDraft(second)
        assertNull(state.pendingDraft)
        assertFalse(state.hasPendingDraft)
    }
}
