package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun resultDiscussionCapturesEarlierPagesAndManualMarksOnlyForTheOriginalSession() {
        val previous = result.copy(source = source.copy(task = "earlier"))
        val readInDialog = result.copy(unread = false)
        val other = result.copy(source = source.copy(profile = "beta"))
        val results = mutableListOf(previous, readInDialog, other)
        val snapshot = privateEntrySnapshot(session, entry, results, { true }, { false })
        val captured = requireNotNull(source.discussionEntry(session, snapshot))
        results.add(result.copy(source = source.copy(task = "after")))
        assertEquals(setOf(previous.key), captured.snapshot.results)
        assertEquals(setOf("local:a", "lineage:$live"), captured.snapshot.marks)
        assertTrue(captured.matches(session))
        assertFalse(captured.matches(SessionState("a")))
        assertNull(other.source.discussionEntry(session, snapshot))
        assertNull(source.copy(owner = "elsewhere", storedId = "elsewhere").discussionEntry(session, snapshot))
        assertNull(source.copy(kind = ResultKind.Legacy).discussionEntry(session, snapshot))
        session.clearUnavailableHistory()
        assertFalse(captured.matches(session))
        assertNull(source.discussionEntry(session, snapshot))
    }

    @Test fun groupDiscussionCannotMarkAnotherRoomOrAReboundDraftAsRead() {
        val room = HostedGroupRoom("alpha", "one", "同名", emptyList(), true, 1L)
        val group = source.copy(kind = ResultKind.Group, owner = room.key)
        val delivered = result.copy(source = group, eventId = "old")
        val snapshot = groupEntrySnapshot(room, HostedGroupHistory(), listOf(delivered), { true }, { false })
        assertNull(group.discussionEntry(session, snapshot))
        session.hostedRoomKey = room.key
        val captured = requireNotNull(group.discussionEntry(session, snapshot))
        assertEquals(setOf(delivered.key), captured.snapshot.results)
        assertEquals(setOf(room.key), captured.snapshot.marks)
        assertNull(source.discussionEntry(session, snapshot))
        assertNull(group.copy(profile = "beta").discussionEntry(session, snapshot))
        session.hostedRoomKey = "other"
        assertFalse(captured.matches(session))
        assertNull(group.discussionEntry(session, snapshot))
    }

    @Test fun openingAnExplicitForkDoesNotReadTheParentOrClearItsManualMark() {
        val child = entry.copy(sessionId = stored, aliases = setOf(live, stored), branchedFrom = "live")
        val parentResult = result.copy(source = source.copy(storedId = "live", task = "parent"))
        val childResult = result.copy(source = source.copy(owner = "stored", task = "child"))
        val rows = listOf(parentResult, childResult, result)
        val seen = privateEntrySnapshot(null, child, rows, { true }, { false })
        assertEquals(setOf(childResult.key), seen.results)
        assertEquals(setOf("fork:$stored"), seen.marks)
        assertEquals(2, seen.count)
    }

    @Test fun anAlreadyOpenForkDoesNotReadItsParentsAlias() {
        val child = entry.copy(sessionId = stored, aliases = setOf(live, stored), forkAfterRowId = 7L)
        session.sessionId = "stored"
        val parentResult = result.copy(source = source.copy(storedId = "live", task = "parent"))
        val childResult = result.copy(source = source.copy(owner = "stored", task = "child"))
        val seen = privateEntrySnapshot(session, child, listOf(childResult, parentResult), { true }, { false })
        assertEquals(setOf("local:a", "fork:$stored"), seen.marks)
        assertEquals(setOf(childResult.key), seen.results)
    }

    @Test fun linearCompressionStillConsumesEarlierResultsAndOneLineageMarker() {
        val past = result.copy(source = source.copy(storedId = "live", task = "original"))
        val seen = privateEntrySnapshot(session, entry, listOf(past, result), { true }, { false })
        assertEquals(setOf(result.key, past.key), seen.results)
        assertEquals(setOf("local:a", "lineage:$live"), seen.marks)
    }

    @Test fun aLinkOrArchivedChildLimitsDirectReadsAndAlertsInEitherDirection() {
        val parent = DirectorySession(live, setOf(live, stored), "Parent", 2L, false)
        val child = entry.copy(sessionId = stored, aliases = setOf(live, stored))
        val link = SessionForkLink(live, stored, parent.title, child.title)
        val directory = SessionDirectory(stored = listOf(parent, child))
        val parentResult = result.copy(source = source.copy(storedId = "live", task = "parent"))
        val childResult = result.copy(source = source.copy(owner = "stored", task = "child"))
        val rows = listOf(parentResult, childResult, result)
        val active = SessionIdentityIndex.from(directory, forkLinks = listOf(link))
        val archived =
            SessionIdentityIndex.from(
                SessionDirectory(stored = listOf(parent)),
                archived = listOf(child.copy(archived = true, branchedFrom = "live")),
            )
        for (index in listOf(active, archived)) {
            val first = privateEntrySnapshot(null, parent, rows, { true }, { false }, index)
            val second = privateEntrySnapshot(null, child, rows, { true }, { false }, index)
            assertEquals(setOf(parentResult.key), first.results)
            assertEquals(setOf(childResult.key), second.results)
            assertEquals(setOf("lineage:$live"), first.marks)
            assertEquals(setOf("fork:$stored"), second.marks)
            assertEquals(setOf(live), first.privateScope?.sessions)
            assertEquals(setOf(stored), second.privateScope?.sessions)
            assertEquals(UnreadSnapshot(), privateEntrySnapshot(session, null, rows, { true }, { false }, index))
        }
    }

    @Test fun laterForkEvidenceInvalidatesAnUnreadReceiptBeforeVisibility() {
        val before = SessionIdentityIndex.from(SessionDirectory(stored = listOf(entry)))
        val after =
            SessionIdentityIndex.from(
                SessionDirectory(stored = listOf(entry.copy(sessionId = stored, branchedFrom = "live"))),
            )
        val captured = privateEntrySnapshot(session, entry, listOf(result), { true }, { false }, before)
        val receipt = requireNotNull(captured.privateScope)
        assertTrue(receipt.retains(session, before))
        assertFalse(receipt.retains(session, after))
        session.storedSessionId = null
        assertFalse(receipt.retains(session, after))
        session.sessionId = "other"
        assertFalse(receipt.retains(session, before))
    }

    @Test fun aResultSpanningTheForkCannotAppearInEitherPreviewOrAnAutomaticRead() {
        val parent = DirectorySession(live, setOf(live, stored), "Parent", 2L, false)
        val child = entry.copy(sessionId = stored, aliases = setOf(live, stored), branchedFrom = "live")
        val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(parent, child)))
        for (row in listOf(parent, child)) {
            val item = SessionSidebarItem("id", "Row", null, false, 1L, {}, row, row.routingKeys(index.forkChildKeys))
            val summary = privateMessageSummary(item, null, listOf(result), emptyList(), index = index)
            assertEquals("", summary.preview)
            assertEquals(0, summary.unread)
            assertTrue(summary.unreadItems.results.isEmpty())
            val snapshot = privateEntrySnapshot(null, row, listOf(result), { false }, { false }, index)
            assertTrue(snapshot.results.isEmpty())
        }
        val own = result.copy(source = source.copy(owner = "stored"))
        val item = SessionSidebarItem("id", "Child", null, false, 1L, {}, child, setOf(stored))
        val summary = privateMessageSummary(item, null, listOf(own), emptyList(), index = index)
        assertEquals(own.body, summary.preview)
        assertEquals(setOf(own.key), summary.unreadItems.results)
    }

    @Test fun aVerifiedRuntimeAndStoragePairIsStillOneReadableFork() {
        val branch = entry.copy(branchedFrom = "other")
        val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(branch)))
        val seen = privateEntrySnapshot(session, branch, listOf(result), { true }, { false }, index)
        assertEquals(setOf(result.key), seen.results)
        assertEquals(setOf("local:a", "fork:$stored"), seen.marks)
        assertTrue(requireNotNull(seen.privateScope).retains(session, index))
    }

    @Test fun aMixedDraftNeverExposesCachedMessagesOrPromptsInTheFeed() {
        val child = entry.copy(sessionId = stored, branchedFrom = "live")
        val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(child)))
        val cache = ChatMsg("assistant", listOf(Part.Text("hidden reply")))
        val row =
            SessionSidebarItem(
                key = "local:a",
                title = "Draft",
                status = null,
                selected = true,
                lastActiveAt = 1L,
                onSelect = {},
                hasLocalDraft = true,
                profileName = "alpha",
            )
        val summary =
            privateMessageSummary(
                row,
                session,
                listOf(result),
                listOf(MessageRequest("question", "clarify", 2L)),
                cached = cache,
                index = index,
            )
        assertEquals("草稿", summary.preview)
        assertEquals(0, summary.unread)
        assertTrue(summary.unreadItems.notices.isEmpty())
    }

    @Test fun metadataForADifferentBotCannotSplitThisLinearChain() {
        val other = profileSessionKey("beta", "stored")
        val unrelated = DirectorySession(other, setOf(other), "Same title", 1L, false)
        val index =
            SessionIdentityIndex.from(
                SessionDirectory(stored = listOf(entry)),
                archived = listOf(unrelated.copy(branchedFrom = "live", archived = true)),
            )
        val snapshot = privateEntrySnapshot(session, entry, listOf(result), { false }, { false }, index)
        assertEquals(setOf(result.key), snapshot.results)
        assertTrue(requireNotNull(snapshot.privateScope).retains(session, index))
    }

    @Test fun removingTheLastForkLinkCannotReviveAQuarantinedReadReceipt() {
        val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(entry)))
        val shown = privateEntrySnapshot(session, null, listOf(result), { true }, { false }, index)
        val receipt = requireNotNull(shown.privateScope)
        assertTrue(receipt.retains(session, index))
        assertEquals(setOf(result.key), shown.results)

        session.forkQuarantined = true
        assertFalse(receipt.retains(session, index))
        assertEquals(UnreadSnapshot(), privateEntrySnapshot(session, null, listOf(result), { true }, { false }, index))
        assertEquals(UnreadSnapshot(), privateEntrySnapshot(session, entry, listOf(result), { true }, { false }, index))
    }

    @Test fun aLocalForkLinkSeparatesAnUnrefreshedRowBeforeTheFirstRead() {
        val link = SessionForkLink(live, stored, "Parent", "Branch")
        val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(entry)), forkLinks = listOf(link))
        val parent = result.copy(source = source.copy(storedId = "live", task = "parent"))
        val child = result.copy(source = source.copy(owner = "stored", task = "child"))
        val results = listOf(result, parent, child)
        val read = privateEntrySnapshot(null, entry, results, { true }, { false }, index)
        assertEquals(setOf(child.key), read.results)
        assertEquals(setOf("fork:$stored"), read.marks)
        assertEquals(2, read.count)
        assertEquals(UnreadSnapshot(), privateEntrySnapshot(session, entry, results, { true }, { false }, index))
        val opened =
            SessionState("branch").apply {
                botProfile = "alpha"
                sessionId = "stored"
            }
        assertTrue(requireNotNull(read.privateScope).retains(opened, index))
        assertFalse(requireNotNull(read.privateScope).retains(session, index))
    }
}
