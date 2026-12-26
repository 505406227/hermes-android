package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatMenuTargetTest {
    @Before fun setupDispatcher() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetDispatcher() = Dispatchers.resetMain()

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
        session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
        assertFalse(session.matchesChatMenu(session, initial))
        session.writePolicy = SessionWritePolicy.Writable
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
    fun archivePreviewWinsEvenWhileTheLocalSessionHasNotFlippedToReadOnly() {
        val archived = entry.copy(archived = true)
        val session = SessionState("chat").apply { botProfile = "alpha" }
        assertTrue(session.matchesChatMenu(session, session.accessRevision))
        assertNull(row.withCurrentChatStatus(listOf(session), mapOf("alpha" to listOf(archived))))
        assertNull(row.copy(cloudArchived = true).withCurrentChatStatus(emptyList(), emptyMap()))
        assertNull(row.copy(directoryEntry = archived).withCurrentChatStatus(emptyList(), emptyMap()))
        assertEquals(row, row.withCurrentChatStatus(listOf(session), mapOf("beta" to listOf(archived))))
    }

    @Test
    fun runningAndApprovalChangesAreReadFromTheCurrentSessionIncludingItsStoredTip() {
        val session =
            SessionState("chat").apply {
                botProfile = "alpha"
                sessionId = "runtime"
                storedSessionId = "tip"
            }
        val sessions = listOf(session)
        val running = Job()
        session.runJob = running
        try {
            val updated = requireNotNull(row.withCurrentChatStatus(sessions, emptyMap()))
            assertEquals("请先停止回复", updated.deletionBlockedReason)
            assertFalse(assessSessionDelete(updated, null).canDelete)
            session.botProfile = "beta"
            assertEquals(row, row.withCurrentChatStatus(sessions, emptyMap()))
        } finally {
            running.cancel()
        }
        session.botProfile = "alpha"
        assertEquals(row, row.withCurrentChatStatus(sessions, emptyMap()))
        val payload =
            JSONObject()
                .put("prompt_id", "title-review")
                .put("command", "fixture")
                .put("description", "fixture")
                .put("choices", JSONArray(listOf("once", "deny")))
        val approval = requireNotNull(nativeApproval(payload)).toPart()
        session.live = LiveTurn().apply { parts = listOf(approval) }
        val waiting = requireNotNull(row.withCurrentChatStatus(sessions, emptyMap()))
        assertTrue(waiting.hasPendingApproval)
        assertFalse(assessSessionDelete(waiting, null).canDelete)
        session.live = null
        assertEquals(row, row.withCurrentChatStatus(sessions, emptyMap()))
    }

    @Test
    fun aTitleCommandCannotStartAfterTheRouteChangesOrFollowAReplacedComposer() {
        val session =
            SessionState("open").apply {
                botProfile = "alpha"
                sessionId = "root"
                storedSessionId = "tip"
                input = "/title 将要保存的标题"
            }
        var originalRoute = true
        var sameOwner = true
        val spec = requireNotNull(typedSlashCommand(session.input, SlashCommandCapabilities(sessionAuthority = true)))
        val command = ComposerCommand(ComposerCommandDraft(session) { originalRoute }, spec, selected = false)
        val current = requireNotNull(ChatTitleRequest.open(command, row, callbacks) { sameOwner })
        assertEquals("将要保存的标题", current.argument)
        val wrongTip = row.copy(directoryEntry = entry.copy(storedSessionId = root))
        assertNull(ChatTitleRequest.open(command, wrongTip, callbacks) { true })
        assertFalse(wrongTip.targetsHistory(session))
        session.storedSessionId = "sibling"
        assertNull(current.current(row))
        session.storedSessionId = "tip"
        assertNull(ChatTitleRequest.open(command, row.copy(profileName = "beta"), callbacks) { true })
        originalRoute = false
        assertNull(ChatTitleRequest.open(command, row, callbacks) { sameOwner })
        assertEquals(row, current.current(row))
        assertNull(current.current(row.copy(directoryEntry = entry.copy(storedSessionId = root))))
        assertEquals("/title 将要保存的标题", session.input)
        sameOwner = false
        assertNull(current.current(row))
        sameOwner = true
        session.input = "新草稿"
        assertNull(current.current(row))
        current.clearCommand()
        assertEquals("新草稿", session.input)
    }

    @Test
    fun anAcknowledgedTitleIsVisibleBeforePollingAndCanBeChangedBackImmediately() =
        runTest {
            val state = ChatState()
            val current =
                SessionState("open").apply {
                    botProfile = "alpha"
                    sessionId = "root"
                    storedSessionId = "tip"
                    title = entry.title
                }
            val other =
                SessionState("other").apply {
                    botProfile = "beta"
                    sessionId = "tip"
                    title = "另一助手"
                }
            val branch =
                SessionState("branch").apply {
                    botProfile = "alpha"
                    sessionId = "tip"
                    storedSessionId = "descendant"
                    title = "另一分支"
                }
            val child = entry.copy(sessionId = tip, storedSessionId = profileSessionKey("alpha", "descendant"), title = "另一分支")
            val foreignId = profileSessionKey("beta", "tip")
            val foreign = entry.copy(sessionId = foreignId, storedSessionId = foreignId, title = "另一助手")
            val archives = mutableMapOf("alpha" to listOf(entry, child), "beta" to listOf(foreign))
            try {
                state.sessions.putAll(listOf(current, other, branch).associateBy { it.key })
                state.currentKey = current.key
                state.directory = SessionDirectory(stored = listOf(entry, child, foreign), loading = true, checkedThrough = 13L)
                val generation = current.confirmedTitleRevision
                state.confirmChatTitle("alpha", "tip", "已保存", archives)
                assertEquals(generation + 1L, current.confirmedTitleRevision)
                assertEquals("已保存", current.displayTitle)
                assertEquals("另一助手", other.title)
                assertEquals("另一分支", branch.title)
                assertEquals(listOf(entry.copy(title = "已保存"), child, foreign), state.directory.sessions())
                assertEquals(listOf(entry.copy(title = "已保存"), child), archives["alpha"])
                assertEquals(listOf(foreign), archives["beta"])
                assertTrue(state.directory.loading)
                assertEquals(13L, state.directory.checkedThrough)
                val shown = sessionSidebarItems(state, {}, {}).single { it.selected }
                assertEquals("已保存", shown.title)
                val rename =
                    callbacks.copy(
                        onRename = { _, title ->
                            state.confirmChatTitle("alpha", "tip", title, archives)
                            Result.success(Unit)
                        },
                    )
                assertTrue(saveChatTitle(shown, shown, rename, entry.title).isSuccess)
                assertEquals(entry.title, current.displayTitle)
                assertEquals(
                    entry.title,
                    state.directory
                        .sessions()
                        .first()
                        .title,
                )
                assertEquals(generation + 2L, current.confirmedTitleRevision)
            } finally {
                state.dispose()
            }
        }

    @Test
    fun onlyRecoverableConnectionIssuesCanKeepTheSameRenameEditor() {
        for (issue in ControlIssue.entries) {
            val retry = issue == ControlIssue.Offline || issue == ControlIssue.Restricted || issue == ControlIssue.Unknown
            assertEquals(if (retry) issue else null, issue.renamePause())
        }
        val review = SessionEditReview(ChatEdit.Rename, "alpha" to "tip", row)
        val pause = callbacks.copy(onRename = { _, _ -> error("offline") }, shelfIssue = { ControlIssue.Offline })
        assertTrue(review.retains(row))
        assertFalse(review.retains(row.copy(directoryEntry = entry.copy(storedSessionId = root))))
        assertFalse(review.allows(row, resolveSidebarRowActionPolicy(row, false, pause, null)))
    }

    @Test
    fun inlineRenameDoesNotReplaceATitleBeforeTheUserCanSeeIt() =
        runTest {
            val names = mutableListOf<Pair<SessionSidebarItem, String>>()
            val rename =
                callbacks.copy(
                    onRename = { item, name ->
                        names.add(item to name)
                        Result.success(Unit)
                    },
                )
            val changed = row.copy(title = "远端改名")
            val refreshed = changed.copy(lastActiveAt = 17L)
            assertTrue(saveChatTitle(row, changed, rename, "草稿").isFailure)
            assertTrue(names.isEmpty())
            assertTrue(saveChatTitle(changed, refreshed, rename, "草稿").isSuccess)
            assertEquals(listOf(refreshed to "草稿"), names)
        }

    @Test
    fun inlineRenameChecksTheLatestPolicyAndPhysicalSession() =
        runTest {
            val rename = callbacks.copy(onRename = { _, _ -> error("Unexpected rename") })
            for (other in listOf(
                null,
                row.copy(selected = false),
                row.copy(profileName = "beta"),
                row.copy(directoryEntry = entry.copy(storedSessionId = root)),
                row.copy(sourceChannel = "telegram"),
            )) {
                assertTrue(saveChatTitle(row, other, rename, "草稿").isFailure)
            }
            assertTrue(saveChatTitle(row, row, callbacks, "草稿").isFailure)
            assertTrue(saveChatTitle(row, row, rename.copy(shelfIssue = { ControlIssue.Denied }), "草稿").isFailure)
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
