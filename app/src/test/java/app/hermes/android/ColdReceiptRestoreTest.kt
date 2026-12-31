package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ColdReceiptRestoreTest {
    private val observed =
        SavedSession(
            sid = "same",
            botProfile = "writer",
            sourceChannel = "gateway",
            observedNative = NativeCheckpoint("a".repeat(32), 1L, "adm-watch", maybeAccepted = true),
        )
    private val submitted =
        observed.copy(
            observedNative = null,
            nativePending = NativeCheckpoint("b".repeat(32), 2L, "adm-send", maybeAccepted = true),
            createKey = "send",
            pendingText = "sent once",
        )

    @Test
    fun restorationChecksTheCurrentSlotAfterIdentityChangesAndIgnoresAliasesRoomsAndOtherOwners() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
            try {
                val row = SavedSession("target", botProfile = "writer")
                val alias = state.trackSession("alias", "writer", exactSlotOnly = true)
                alias.storedSessionId = row.sid
                val room = state.trackSession("room", "writer", exactSlotOnly = true)
                room.hostedRoomKey = "group"
                room.sessionId = row.sid
                val other = state.trackSession(row.sid, "other", exactSlotOnly = true)
                val archive = state.trackSession(row.sid, row.botProfile, localArchive = true)
                val owner = state.restoreSavedSession(row)
                assertEquals(5, state.sessions.size)
                assertTrue(owner !== alias && owner !== room)
                assertTrue(owner === state.restoreSavedSession(row))
                assertTrue(other === state.restoreSavedSession(row.copy(botProfile = "other")))
                assertTrue(archive === state.restoreSavedSession(row.copy(localArchive = true)))

                // An earlier row's synchronous callbacks can change identity without changing the map size.
                owner.sessionId = "moved"
                val replacement = state.restoreSavedSession(row)
                assertTrue(owner !== replacement)
                assertTrue(replacement === state.trackSession(row.sid, row.botProfile))
                assertEquals(6, state.sessions.size)
                assertEquals(state.sessions.keys.toSet(), state.order.toSet())
                assertEquals(state.sessions.size, state.order.size)
                assertEquals(row.sid, alias.storedSessionId)
                assertEquals("group", room.hostedRoomKey)
            } finally {
                state.dispose()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun retryingRestorationReusesTheSameReceiptReaders() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val rows = listOf(submitted, observed)
            val state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
            try {
                restoreTargets(state, rows)
                val originalKeys = state.sessions.keys.toSet()
                assertEquals(2, originalKeys.size)
                for (retry in listOf(rows, rows.reversed())) {
                    restoreTargets(state, retry)
                    assertEquals(originalKeys, state.sessions.keys.toSet())
                    assertIndependentReceipts(sessionRowsForPersist(state.order, state.sessions))
                }
            } finally {
                state.dispose()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun assertIndependentReceipts(rows: List<SavedSession>) {
        assertEquals(2, rows.size)
        for (expected in listOf(observed, submitted)) {
            val actual =
                rows.single { it.nativePending == expected.nativePending && it.observedNative == expected.observedNative }
            assertEquals(expected.botProfile, actual.botProfile)
            assertEquals(expected.sid, actual.sid)
            assertEquals(expected.createKey.orEmpty(), actual.createKey.orEmpty())
            assertEquals(expected.pendingText.orEmpty(), actual.pendingText.orEmpty())
        }
    }

    @Test
    fun anUnfinishedRestorePreservesDifferentAdmissionsButAcceptsCompletionInMemory() {
        for ((disk, memory) in listOf(observed to submitted, submitted to observed)) {
            val plan =
                persistPlan(
                    restored = false,
                    diskHasEntries = true,
                    disk = listOf(disk),
                    memory = listOf(memory),
                )
            val merged = requireNotNull(plan)
            assertIndependentReceipts(merged)
            assertIndependentReceipts(unionSessionLists(merged, listOf(memory)))
            val completed = observed.copy(observedNative = null, updatedAt = 42L)
            assertEquals(completed, unionSessionLists(listOf(disk), listOf(completed)).single())
        }
    }

    @Test
    fun distinctReceiptsSurviveTwoRestoresWithoutCloningTheEditorOrItsQueue() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            for (first in listOf(observed, submitted)) {
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val queue = ComposerQueue(listOf(QueuedPrompt("next", "queued once")), paused = true)
                assertTrue(ComposerDraftStore(prefs).save(first.localSlot, queue, "unsent"))
                var rows = listOf(observed, submitted).map { it.copy(updatedAt = if (it == first) 20L else 10L) }
                repeat(2) {
                    val editor = prefs.edit()
                    writeSavedSessionIndex(editor, rows, readSavedSessionIndex(prefs))
                    assertTrue(editor.commit())
                    val saved = readSavedSessionIndex(prefs).entries
                    assertIndependentReceipts(saved)
                    val state = ChatState(ComposerDraftStore(prefs))
                    try {
                        restoreTargets(state, saved)
                        assertEquals(1, state.sessions.values.count { it.input == "unsent" })
                        val withQueue = state.sessions.values.single { it.queue.entries.isNotEmpty() }
                        assertEquals("unsent", withQueue.input)
                        val onlyPrompt = withQueue.queue.entries.single()
                        assertEquals("queued once", onlyPrompt.text)
                        assertTrue(withQueue.queue.paused)
                        rows = sessionRowsForPersist(state.order, state.sessions)
                        assertIndependentReceipts(rows)
                    } finally {
                        state.dispose()
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun attachingAReceiptReaderCannotCloneTheComposerOrStealAnUnmovedDraft() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            for (pending in listOf(null, "held")) {
                val store = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val rows =
                    listOf(observed, submitted).map { row ->
                        row.copy(unmovedDraftSlot = pending?.let { "pending:$it" }, unmovedDraftSource = pending)
                    }
                val slot = rows.first().localSlot
                val queue = ComposerQueue(listOf(QueuedPrompt("next", "queued once")), paused = true)
                assertTrue(store.save(slot, queue, "unsent"))
                val state = ChatState(store)
                try {
                    restoreTargets(state, reopen(rows))
                    val writer = state.sessions.values.single { it.input == "unsent" }
                    val reader = state.sessions.values.single { it !== writer }
                    state.useSessionDraft(reader)
                    state.useSessionDraft(writer)
                    assertTrue(reader.directoryViewOnly)
                    assertTrue(reader.input.isBlank() && reader.queue.entries.isEmpty())
                    assertTrue(reader.composerSlot != writer.composerSlot && reader.composerSlot != newComposerSlot("writer"))
                    assertEquals(slot, writer.composerSlot)
                    assertEquals("unsent", writer.input)
                    assertEquals(queue, writer.queue)
                    val persisted = reopen(sessionRowsForPersist(state.order, state.sessions))
                    assertIndependentReceipts(persisted)
                    assertTrue(persisted.all { it.localSlot == slot })
                } finally {
                    state.dispose()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aNeverSubmittedReceiptReturnsOnlyToItsStillAuthorizedEditor() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val store = ComposerDraftStore(prefs)
            val slot = observed.localSlot
            assertTrue(store.save(slot, ComposerQueue(), "new edit"))
            val state = ChatState(store)
            try {
                val unsent = submitted.copy(nativePending = NativeCheckpoint(), pendingText = "not sent")
                restoreTargets(state, listOf(observed.copy(updatedAt = 40L), unsent))
                val writer = state.sessions.values.single { it.input == "new edit" }
                val reader = state.sessions.values.single { it !== writer }
                assertFalse(state.returnUnsubmittedExisting(reader) { it === writer })
                writer.botProfile = "another"
                assertFalse(state.returnUnsubmittedExisting(reader) { false })
                writer.botProfile = "writer"
                assertEquals("not sent", reader.pendingText)
                assertEquals("new edit", writer.input)
                assertTrue(writer.queue.entries.isEmpty())
                assertFalse(state.returnedDrafts.waiting)
                assertTrue(state.returnUnsubmittedExisting(reader) { false })
                assertFalse(state.returnUnsubmittedExisting(reader) { false })
                assertTrue(
                    state.returnedDrafts.commit(prefs, store) { editor ->
                        val entries = sessionRowsForPersist(state.order, state.sessions)
                        writeSavedSessionIndex(editor, entries, readSavedSessionIndex(prefs))
                    },
                )
                assertEquals("new edit", store.read(slot))
                val queue = store.readQueue(slot)
                assertTrue(queue.paused)
                assertEquals("send", queue.entries.single().id)
                assertEquals("not sent", queue.entries.single().text)
                assertEquals(observed.observedNative, readSavedSessionIndex(prefs).entries.single().observedNative)
            } finally {
                state.dispose()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun reopen(rows: List<SavedSession>): List<SavedSession> {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val editor = prefs.edit()
        writeSavedSessionIndex(editor, rows, readSavedSessionIndex(prefs))
        assertTrue(editor.commit())
        return readSavedSessionIndex(prefs).entries
    }

    private fun assertOneProgression(
        before: SavedSession,
        after: SavedSession,
    ) {
        val merged = unionSessionLists(listOf(before), listOf(after))
        assertEquals(listOf(after), merged)
        assertEquals(merged, reopen(merged))
        for (rows in listOf(listOf(before, after), listOf(after, before))) {
            assertEquals(listOf(after), reopen(rows))
            assertEquals(listOf(after), unionSessionLists(rows, emptyList()))
            assertEquals(listOf(after), unionSessionLists(emptyList(), rows))
        }
    }

    @Test
    fun replayEpochChangeDoesNotInventASecondObservedAdmission() {
        val cursor = requireNotNull(observed.observedNative)
        val advanced = observed.copy(observedNative = cursor.copy(epoch = "c".repeat(32), firstSequence = 0L), updatedAt = 20L)
        assertOneProgression(observed, advanced)
    }

    @Test
    fun firstPhoneSubmissionBecomingAdmittedReplacesThePreAdmissionSnapshot() {
        val first = FirstPhoneInput.created("account", "writer", "same", "send")
        val before =
            submitted.copy(
                nativePending = requireNotNull(submitted.nativePending).copy(admissionId = ""),
                firstPhoneInput = first,
            )
        assertOneProgression(before, submitted.copy(updatedAt = 20L))
    }

    @Test
    fun identicalInputAndEmptyAdmissionsDoNotCollapseDifferentSubmissionKeys() {
        val first = submitted.copy(nativePending = NativeCheckpoint(maybeAccepted = true))
        val second = first.copy(createKey = "second")
        val expected = setOf(first, second)
        for (rows in listOf(listOf(first, second), listOf(second, first))) {
            val merged = unionSessionLists(rows.take(1), rows.drop(1))
            for (actual in listOf(merged, reopen(rows), reopen(merged), unionSessionLists(rows, emptyList()))) {
                assertEquals(2, actual.size)
                assertEquals(expected, actual.toSet())
            }
        }
    }

    @Test
    fun anUnfinishedRestoreWithMultipleDiskReceiptsDoesNotDropThemForACheckpointlessMemoryRow() {
        for (ts in listOf(0L, 99L)) {
            val memoryRow = observed.copy(observedNative = null, updatedAt = ts)
            val merged = unionSessionLists(listOf(observed, submitted), listOf(memoryRow))
            assertIndependentReceipts(merged)
        }
        val restricted =
            observed.copy(
                observedNative = null,
                archived = true,
                sourceChannel = "telegram",
                updatedAt = 99L,
            )
        val mergedRestricted = unionSessionLists(listOf(observed, submitted), listOf(restricted))
        assertIndependentReceipts(mergedRestricted)
        for (row in mergedRestricted) {
            assertTrue(row.archived)
            assertEquals("telegram", row.sourceChannel)
        }
    }

    @Test
    fun coldStartCollisionPersistsQuarantineHoldsDeniedAndAdoptsNonArchiveCheckpoint() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
            try {
                val s = state.trackSession("same", "writer")
                s.writePolicy = SessionWritePolicy.PendingSourceVerification
                s.sourceChannel = "gateway"
                s.forkQuarantined = true
                val quarantinedItem =
                    observed.copy(
                        observedNative = null,
                        forkQuarantined = true,
                    )
                assertTrue(mergeColdStartCollisionPolicy(s, quarantinedItem, prevQuarantined = false))

                val clean = state.trackSession("adopt", "writer")
                clean.placeholderSid = false
                clean.sourceChannel = "gateway"
                clean.writePolicy = SessionWritePolicy.Writable
                val incoming =
                    SavedSession(
                        sid = "adopt",
                        botProfile = "writer",
                        sourceChannel = "gateway",
                        createKey = "adopt-ck",
                        pendingText = "adopt-text",
                        nativePending = NativeCheckpoint("b".repeat(32), 2L, "adm-adopt", maybeAccepted = true),
                    )
                assertTrue(mergeColdStartCollisionPolicy(clean, incoming))
                assertEquals(incoming.nativePending, clean.nativePending)
                assertEquals("adopt-ck", clean.lastCreateKey)
                assertEquals("adopt-text", clean.pendingText)

                assertTrue(clean.holdPendingIfDenied(true))
                assertTrue(clean.previewUnavailable)
                assertNull(clean.readingPosition)
                assertTrue(clean.messages.isEmpty())
            } finally {
                state.dispose()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun detachedReceiptShellInheritsOwnerQuarantineAndPreSubmitRefusalPreservesCause() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
            try {
                restoreTargets(
                    state,
                    listOf(
                        observed.copy(updatedAt = 20L, forkQuarantined = true),
                        submitted.copy(updatedAt = 10L, forkQuarantined = false),
                    ),
                )
                assertEquals(2, state.sessions.size)
                val detached = state.sessions.values.single { it.receiptEditorKey != null }
                assertTrue(detached.forkQuarantined)
                assertTrue(state.sessions.values.all { it.forkQuarantined })
            } finally {
                state.dispose()
            }
            val forkMsg = "当前会话已分叉，请从列表重新选择原会话，原稿已保留"
            val archMsg = "当前会话已归档，无法继续发送，原稿已保留"
            assertEquals(forkMsg, nativePreSubmitRefusalMessage(FirstTurnMismatch(forkMsg), chatUnavailable = false))
            assertEquals(archMsg, nativePreSubmitRefusalMessage(FirstTurnMismatch(archMsg), chatUnavailable = false))
            assertEquals("请重新选择模型", nativePreSubmitRefusalMessage(FirstTurnMismatch(""), chatUnavailable = false))
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun restoreTargets(
        state: ChatState,
        saved: List<SavedSession>,
    ) {
        val groups = pendingTaskRestoreGroups(saved)
        val targets = mutableListOf<SessionState>()
        for (row in saved.sortedByDescending { it.updatedAt }) {
            val group = Triple(row.botProfile, row.sid, row.localArchive)
            val session = state.restoreSavedSession(row, deferUnmovedMerge = group in groups)
            if (targets.any { it === session }) {
                mergeColdStartCollisionPolicy(session, row)
                continue
            }
            targets.add(session)
            session.sourceChannel = row.sourceChannel
            session.updatedAt = row.updatedAt
            session.lastCreateKey = row.createKey.orEmpty()
            session.pendingText = row.pendingText.orEmpty()
            session.nativePending = row.nativePending
            if (session.nativePending == null) session.observedNative = row.observedNative
        }
    }
}
