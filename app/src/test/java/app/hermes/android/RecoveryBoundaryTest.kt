package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryBoundaryTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private val context = OfflineComposerFixture()
    private val prefs = context.getSharedPreferences("test-chat", 0)
    private val store = ComposerDraftStore(prefs)
    private val image = ComposerAttachment("photo", "image.png", "image/png", 80)

    private fun waiting(id: String) = ComposerQueue(listOf(QueuedPrompt(id, "同一句")))

    private fun JSONObject.reopened() = JSONObject(toString())

    @Test fun literalNullSurvivesBothDraftFormatsAndUnconfirmedSessionReopen() {
        for (files in listOf(emptyList(), listOf(image))) {
            val pending = PendingDraft("null", "first", 1L, "first", native = true, attachments = files, botProfile = "alpha")
            val other = PendingDraft("other", "second", 2L, "second", native = true, botProfile = "beta")
            val slots = decodeDraftTable(encodeDraftTable(listOf(pending, other)).reopened())
            assertEquals(listOf(pending, other), slots.sortedBy { it.updatedAt })
            val legacy = pending.copy(slot = "")
            assertEquals(legacy, decodeDraftTable(encodeDraft(legacy).reopened()).single())

            val saved =
                SavedSession(
                    sid = "chat",
                    botProfile = "alpha",
                    createKey = pending.createKey,
                    pendingText = pending.text,
                    nativePending = NativeCheckpoint(maybeAccepted = true, attachments = files),
                )
            val reopened = requireNotNull(decodeSavedSession(encodeSavedSession(saved).reopened()))
            assertEquals(saved, reopened)
            assertTrue(reopened.nativePending?.hasSubmissionRisk == true)
        }
    }

    @Test fun absentJsonNullAndEmptyBodiesDoNotCreateTextOrDropAttachments() {
        for (empty in listOf(null, JSONObject.NULL, "")) {
            val session = JSONObject().put("sid", "chat").put("pt", empty)
            assertNull(requireNotNull(decodeSavedSession(session.reopened())).pendingText)
            assertNull(decodeDraft(JSONObject().put("text", empty).reopened()))
            val withFile = PendingDraft("", native = true, attachments = listOf(image))
            val encoded = encodeDraft(withFile).put("text", empty)
            assertEquals(withFile, decodeDraft(encoded.reopened()))
            assertEquals("", messageContent(JSONObject().put("output", empty).reopened()))
        }
    }

    @Test fun historyContentPreservesLiteralNullAndLegacyValueTypes() {
        fun body(content: Any) = messageContent(JSONObject().put("content", content).reopened())

        assertEquals("null", body("null"))
        assertEquals("null", messageContent(JSONObject().put("output", "null").reopened()))
        assertEquals("null", messageContent(JSONObject().put("text", "null").put("output", "fallback").reopened()))
        for (field in listOf("text", "content")) {
            val block = JSONObject().put(field, "null")
            assertEquals("null", body(block))
            assertEquals("null", body(JSONArray().put(block)))
            block.put(field, JSONObject.NULL)
            assertEquals("", body(block))
            assertEquals("", body(JSONArray().put(block)))
        }
        assertEquals("null", body(JSONObject().put("text", "null").put("content", "fallback")))
        assertEquals("fallback", body(JSONObject().put("text", JSONObject.NULL).put("content", "fallback")))
        assertEquals("42\nnull\nfalse", body(JSONArray("""[{"text":42},{"content":"null"},{"text":false}]""")))
        assertEquals("7", body(7))
        assertEquals("false", messageContent(JSONObject().put("output", false).reopened()))
        assertEquals("""{"other":42}""", body(JSONObject().put("other", 42)))
    }

    @Test fun interruptedHandoffNeedsTheOriginalBodyAndFilesBeforeRemovingTheDraft() {
        val draft = PendingDraft("原稿", "request", slot = "request", botProfile = "alpha", native = true, attachments = listOf(image))
        val row = SavedSession("chat", botProfile = "alpha", createKey = "request")
        val complete = row.copy(pendingText = draft.text, nativePending = draft.recoveryCheckpoint())
        assertTrue(draftAlreadySaved(draft, listOf(complete)))
        assertNull(complete.interruptedDraft(draft))
        for (partial in listOf(row, row.copy(pendingText = draft.text), row.copy(nativePending = draft.recoveryCheckpoint()))) {
            assertFalse(draftAlreadySaved(draft, listOf(partial)))
            val held = requireNotNull(partial.interruptedDraft(draft))
            assertEquals(draft.attachments, held.attachments)
            assertTrue(held.separateDraft)
            assertTrue(held.draftOnly)
            assertTrue(held.id != row.createKey)
        }
        val fileOnly = draft.copy(text = "")
        assertFalse(draftAlreadySaved(fileOnly, listOf(row)))
        assertEquals(fileOnly.attachments, row.interruptedDraft(fileOnly)?.attachments)
        assertTrue(draftAlreadySaved(fileOnly, listOf(row.copy(nativePending = fileOnly.recoveryCheckpoint()))))
    }

    @Test fun onlyALegacyRootCanRestoreASubmissionWithoutAPhysicalSlot() {
        val legacy = PendingDraft("旧版原稿", "request", botProfile = "alpha", native = true, attachments = listOf(image))
        val row = SavedSession("chat", botProfile = "alpha", createKey = legacy.createKey)
        val decoded = decodeDraftTable(encodeDraft(legacy)).single()
        assertEquals(legacy, decoded)
        assertTrue(decoded.matchesPayload("alpha", "request", legacy.text, listOf(image)))
        assertEquals(legacy.text, row.interruptedDraft(decoded)?.text)
        val mismatched = JSONObject().put("v", 2).put("slots", JSONObject().put("", encodeDraft(legacy)))
        assertTrue(decodeDraftTable(mismatched).isEmpty())
        val wrongSlot = decodeDraftTable(encodeDraftTable(listOf(legacy.copy(slot = "foreign")))).single()
        assertFalse(wrongSlot.hasSubmissionSlot)
        assertNull(row.interruptedDraft(wrongSlot))
        assertFalse(wrongSlot.matchesPayload("alpha", "request", legacy.text, listOf(image)))
        val edited = row.copy(pendingText = "另一条", nativePending = legacy.recoveryCheckpoint())
        assertFalse(draftAlreadySaved(legacy.copy(text = ""), listOf(edited)))
    }

    @Test fun retryingAnInterruptedTransferKeepsOneCopyAndDoesNotEraseALaterEdit() {
        val fault = StorageFault()
        val disk = ComposerDraftStore(fault)
        val state = ChatState(disk)
        val editor = state.trackSession("chat", "alpha")
        state.useSessionDraft(editor)
        val draft = PendingDraft("原稿", "request", slot = "request", botProfile = "alpha", native = true, attachments = listOf(image))
        val row = SavedSession("chat", botProfile = "alpha", createKey = "request")
        val returned = state.returnedDrafts

        fun stage() {
            val item = requireNotNull(row.interruptedDraft(draft))
            val held = NewChatDraft(editor.queue.holdForReview(item), editor.input, editor.draftAttachments)
            returned.stage(editor, draft.createKey, held, "待核对", expected = draft, checkpoint = row.returnedCheckpoint())
        }
        try {
            fault.original
                .edit()
                .putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
                .commit()
            fault.writable = false
            stage()
            assertEquals(setOf(row.returnedCheckpoint()), returned.returningCheckpoints())
            val initial = editor.queue.entries.single()
            assertFalse(returned.commit(fault, disk) {})
            editor.input = "正在编辑"
            stage()
            assertEquals(listOf(initial), editor.queue.entries)
            val later = draft.copy(updatedAt = 7L)
            fault.original
                .edit()
                .putString(KEY_DRAFT, encodeDraftTable(listOf(later)).toString())
                .commit()
            fault.writable = true
            assertTrue(returned.commit(fault, disk) {})
            assertTrue(returned.returningCheckpoints().isEmpty())
            assertEquals(listOf(later), readDraftTableWithout(fault, ""))
            assertEquals("正在编辑", disk.read(editor.composerSlot))
            assertEquals(listOf(initial), disk.readQueue(editor.composerSlot).entries)
        } finally {
            state.dispose()
        }
    }

    @Test fun retryingTheSameFirstMessageCommitsTheLatestEditWithoutAnExtraQueueEntry() {
        for (publish in listOf(false, true)) {
            for (edit in listOf("已修改", "", "原稿")) assertFirstMessageRetry(publish, edit)
        }
    }

    private fun assertFirstMessageRetry(
        publish: Boolean,
        latest: String,
    ) {
        val fault = StorageFault()
        val disk = ComposerDraftStore(fault)
        val state = ChatState(disk)
        val draft = PendingDraft("原稿", "request", slot = "request", botProfile = "alpha", native = true)

        fun recover(): Boolean {
            val shell = state.restoreSubmission(draft.createKey, draft.botProfile)
            return state.returnUnsubmittedNewSession(
                shell,
                draft.createKey,
                shell.queue,
                shell.input,
                shell.draftAttachments,
                "待核对",
                fault,
                unsentTurn = QueuedPrompt(draft.createKey, draft.text),
            )
        }
        try {
            fault.original
                .edit()
                .putString(KEY_DRAFT, encodeDraftTable(listOf(draft)).toString())
                .commit()
            val editor = state.newChatFor("alpha")
            fault.publishInMemory = publish
            fault.writable = false
            assertFalse(recover())
            assertEquals("原稿", editor.input)
            assertTrue(editor.queue.entries.isEmpty())
            val revision = fault.original.getString("delivery-revision", null)
            editor.input = latest
            val other = StorageFault()
            assertFalse(state.returnedDrafts.commit(other, disk) { fail("cross-account editor") })
            assertTrue(state.returnedDrafts.waiting)
            fault.writable = true
            assertTrue(recover())
            assertTrue(revision != fault.original.getString("delivery-revision", null))
            assertFalse(state.returnedDrafts.waiting)
            state.newChatFor("beta")
            assertTrue(state.returnedDrafts.commit(fault, disk) {})
            assertEquals(latest, disk.read(editor.composerSlot))
            assertTrue(disk.readQueue(editor.composerSlot).entries.isEmpty())
            assertTrue(readDraftTableWithout(fault, "").isEmpty())
        } finally {
            state.dispose()
        }
    }

    @Test fun anIncompleteIndexDoesNotAuthorizeReplacingAnotherMessageOrRewritingAnUncertainReceipt() {
        val draft = PendingDraft("原稿", "request", slot = "request", botProfile = "alpha", native = true, attachments = listOf(image))
        val row = SavedSession("chat", botProfile = "alpha", createKey = "request")
        for (other in listOf(
            row.copy(botProfile = "beta"),
            row.copy(localArchive = true),
            row.copy(forkQuarantined = true),
            row.copy(createKey = "other"),
            row.copy(pendingText = "不同内容"),
            row.copy(nativePending = NativeCheckpoint(attachments = listOf(image.copy(id = "other")))),
            row.copy(nativePending = NativeCheckpoint(maybeAccepted = true)),
            row.copy(nativePending = NativeCheckpoint(admissionId = "already-accepted")),
            row.copy(observedNative = NativeCheckpoint(admissionId = "observed")),
            row.copy(desktopUnconfirmed = true),
        )) {
            assertFalse(draftAlreadySaved(draft, listOf(other)))
            assertNull(other.interruptedDraft(draft))
        }
        assertNull(row.interruptedDraft(draft.copy(slot = "other-slot")))
        assertNull(row.interruptedDraft(draft.copy(attachments = listOf(damagedComposerAttachment))))
    }

    @Test fun conflictingEditsRetainTheirOwnModelBodyAndAttachments() {
        val selected = FirstTurnModel("alpha", "local", "first")
        val other = selected.copy(model = "second")
        val draft =
            PendingDraft(
                "原稿",
                "request",
                slot = "request",
                botProfile = "alpha",
                native = true,
                attachments = listOf(image),
                firstTurn = selected,
            )
        val saved =
            SavedSession(
                "chat",
                botProfile = "alpha",
                createKey = draft.createKey,
                pendingText = draft.text,
                nativePending = draft.recoveryCheckpoint(),
            )
        assertTrue(draft.matchesPayload("alpha", draft.createKey, draft.text, draft.attachments, selected))
        assertFalse(draft.matchesPayload("alpha", draft.createKey, draft.text, draft.attachments, other))
        assertFalse(draft.matchesPayload("alpha", draft.createKey, draft.text, draft.attachments))
        assertTrue(saved.editsForReview(draft).isEmpty())
        for (row in listOf(
            saved.copy(pendingText = "修订"),
            saved.copy(nativePending = draft.recoveryCheckpoint().copy(firstTurn = other)),
            saved.copy(nativePending = draft.recoveryCheckpoint().copy(attachments = listOf(image.copy(id = "revision")))),
        )) {
            assertNull(row.interruptedDraft(draft))
            val edits = row.editsForReview(draft)
            assertEquals(2, edits.size)
            assertTrue(edits.all { it.draftOnly && it.separateDraft && it.id != draft.createKey })
            assertTrue(edits.first().id != edits.last().id)
            assertEquals(draft.text, edits.first().text)
            assertEquals(draft.firstTurn, edits.first().firstTurn)
            assertEquals(draft.attachments, edits.first().attachments)
            assertEquals(row.pendingText, edits.last().text)
            assertEquals(row.nativePending?.firstTurn, edits.last().firstTurn)
            assertEquals(row.nativePending?.attachments, edits.last().attachments)
        }
        assertTrue(saved.copy(forkQuarantined = true, pendingText = "修订").editsForReview(draft).isEmpty())
        assertTrue(saved.copy(nativePending = NativeCheckpoint(maybeAccepted = true)).editsForReview(draft).isEmpty())
        assertFalse(draftAlreadySaved(draft, listOf(saved, saved.copy(sid = "other"))))
    }

    @Test fun matchingTextCannotReplaceTheMissingNativeCheckpoint() {
        val draft =
            PendingDraft(
                "原稿",
                "request",
                slot = "request",
                botProfile = "alpha",
                native = true,
                fromQueue = true,
                phonePrompt = "手机",
                separateDraft = true,
            )
        val row = SavedSession("chat", botProfile = "alpha", createKey = draft.createKey, pendingText = draft.text)
        assertFalse(draftAlreadySaved(draft, listOf(row)))
        val held = requireNotNull(row.interruptedDraft(draft))
        assertTrue(held.draftOnly && held.separateDraft)
        assertEquals(draft.text, held.text)
        assertTrue(draftAlreadySaved(draft, listOf(row.copy(nativePending = draft.recoveryCheckpoint()))))
        assertTrue(draftAlreadySaved(draft.copy(native = false), listOf(row)))
        assertEquals(listOf("原稿", "  "), row.copy(pendingText = "  ").editsForReview(draft).map { it.text })
    }

    @Test fun malformedHeldEditsRemainRawWithoutBecomingReceipts() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val owner = SavedSession("chat", botProfile = "alpha")

        fun held() = encodeSavedSession(owner.copy(pendingText = "旧稿")).put("heldEdit", true)
        val damaged =
            listOf(
                held().put("ws", JSONObject()),
                held().put("observeWs", JSONObject().put("admission", "other")),
                held().put("observeWs", false),
                held().put("archivedRun", 0),
                held().put("rid", 7),
                held().put("firstPhone", JSONObject()),
                held().put("forkQuarantined", "false"),
                held().put("unmovedDraftSlot", "pending:different"),
                encodeSavedSession(owner).put("heldEdit", true),
            )
        val raw = JSONArray().put(encodeSavedSession(owner))
        damaged.forEach { raw.put(it) }
        assertTrue(prefs.edit().putString(KEY_SESSIONS, raw.toString()).commit())
        repeat(2) {
            val snapshot = readSavedSessionIndex(prefs)
            assertEquals(listOf(owner), snapshot.entries)
            assertTrue(snapshot.retainedEdits.isEmpty())
            assertEquals(damaged.map { it.toString() }, snapshot.preservedUnparsedV2Rows.map { it.toString() })
            val writer = prefs.edit()
            writeSavedSessionIndex(writer, snapshot.entries, snapshot)
            assertTrue(writer.commit())
        }
    }

    @Test fun routineDraftFailuresNeverHideCancellationOrErrors() {
        assertFalse(tryRoutineDraftEdit { throw IllegalStateException() })
        for (failure in listOf(java.util.concurrent.CancellationException(), AssertionError())) {
            val thrown = org.junit.Assert.assertThrows(failure.javaClass) { tryRoutineDraftEdit { throw failure } }
            assertTrue(failure === thrown)
        }
    }

    @Test fun aHeldEditBelongsToItsChatEvenWhenItsEditorHasMoved() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val owner = SavedSession("chat", botProfile = "alpha")
        val other = owner.copy(botProfile = "beta")
        val edit = owner.copy(createKey = "old", pendingText = "旧稿", unmovedDraftSlot = "pending:old")
        val held = encodeSavedSession(edit).put("heldEdit", true)
        val anonymous = encodeSavedSession(edit.copy(botProfile = null)).put("heldEdit", true)
        val raw =
            org.json
                .JSONArray()
                .put(encodeSavedSession(owner))
                .put(held)
                .put(anonymous)
        assertTrue(prefs.edit().putString(KEY_SESSIONS, raw.toString()).commit())

        fun save(rows: List<SavedSession>) {
            val writer = prefs.edit()
            writeSavedSessionIndex(writer, rows, readSavedSessionIndex(prefs))
            assertTrue(writer.commit())
        }
        repeat(2) {
            val snapshot = readSavedSessionIndex(prefs)
            assertEquals("alpha", snapshot.entries.single().botProfile)
            assertTrue(snapshot.displacedDrafts.isEmpty())
            assertTrue(snapshot.preservedUnparsedV2Rows.isEmpty())
            assertEquals("旧稿", snapshot.unplacedEdits.single().pendingText)
            save(listOf(owner))
        }
        save(listOf(other))
        assertFalse(prefs.getString(KEY_SESSIONS, null).orEmpty().contains("旧稿"))
        val orphan =
            org.json
                .JSONArray()
                .put(held)
                .put(anonymous)
        assertTrue(prefs.edit().putString(KEY_SESSIONS, orphan.toString()).commit())
        val snapshot = readSavedSessionIndex(prefs)
        assertTrue(snapshot.entries.isEmpty())
        assertTrue(snapshot.preservedUnparsedV2Rows.isEmpty())
        save(emptyList())
        assertFalse(prefs.contains(KEY_SESSIONS))
    }

    @Test fun savesDuringAProfileCheckNeverPromoteAnOlderEditToTheActiveMessage() {
        for (oldKey in listOf(null, "old")) {
            val old = SavedSession("chat", botProfile = "alpha", createKey = oldKey, pendingText = "之前的编辑")
            val current = old.copy(createKey = "new", pendingText = "现在的消息")
            val live = current.copy(nativePending = NativeCheckpoint(admissionId = "accepted"))
            val completed = current.copy(createKey = null, pendingText = null)
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()

            fun store(rows: List<SavedSession>) {
                val edit = prefs.edit()
                writeSavedSessionIndex(edit, rows, readSavedSessionIndex(prefs))
                assertTrue(edit.commit())
            }
            for (initial in listOf(current, live)) {
                store(listOf(old, initial))
                for (active in listOf(initial, initial, completed, completed)) {
                    store(listOf(active))
                    val disk = readSavedSessionIndex(prefs)
                    val kept = disk.entries.single()
                    assertEquals(active.pendingText, kept.pendingText)
                    assertEquals(active.createKey, kept.createKey)
                    assertEquals(active.nativePending?.admissionId, kept.nativePending?.admissionId)
                    assertEquals(old.displacedCheckpoint(), disk.displacedDrafts.single().displacedCheckpoint())
                }
                store(emptyList())
                assertFalse(prefs.contains(KEY_SESSIONS))
            }
        }
    }

    @Test fun differentLegacyEditsWithoutSubmissionIdsRemainDistinctUntilSaved() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val older = SavedSession("chat", botProfile = "alpha", pendingText = "修订甲")
        val later = older.copy(createKey = " ", pendingText = "修订乙")
        val live = older.copy(createKey = "new", pendingText = "已受理", nativePending = NativeCheckpoint(admissionId = "receipt"))
        val edit = prefs.edit()
        val rows = listOf(older, live, older, later, older.copy(pendingText = "已受理"), older.copy(pendingText = null))
        writeSavedSessionIndex(edit, rows, readSavedSessionIndex(prefs))
        assertTrue(edit.commit())
        val snapshot = readSavedSessionIndex(prefs)
        assertEquals(
            "receipt",
            snapshot.entries
                .single()
                .nativePending
                ?.admissionId,
        )
        assertEquals(listOf("修订甲", "修订乙"), snapshot.displacedDrafts.map { it.pendingText })
        val edits = snapshot.displacedDrafts.mapNotNull { it.displacedCheckpoint() }.toSet()
        assertEquals(2, edits.size)
        assertTrue(edits.all { it.key.isEmpty() })
        assertEquals(snapshot.entries, snapshot.entries.withoutReturnedCheckpoints(edits))
    }

    @Test fun aRoutineSavePreservesDisplacedTextOnlyWhileTheConversationExists() {
        val draft = SavedSession("chat", botProfile = "alpha", createKey = "old", pendingText = "独有修订")
        val live = draft.copy(createKey = "new", pendingText = "已受理", nativePending = NativeCheckpoint(admissionId = "receipt"))
        for (order in listOf(listOf(draft, live), listOf(live, draft))) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()

            fun save(rows: List<SavedSession>) {
                val edit = prefs.edit()
                writeSavedSessionIndex(edit, rows, readSavedSessionIndex(prefs))
                assertTrue(edit.commit())
            }
            save(order)
            repeat(3) {
                val snapshot = readSavedSessionIndex(prefs)
                assertEquals(
                    "receipt",
                    snapshot.entries
                        .single()
                        .nativePending
                        ?.admissionId,
                )
                assertEquals("独有修订", snapshot.displacedDrafts.single().pendingText)
                save(snapshot.entries)
            }
            save(listOf(live.copy(botProfile = "beta")))
            val snapshot = readSavedSessionIndex(prefs)
            assertEquals("beta", snapshot.entries.single().botProfile)
            assertTrue(snapshot.displacedDrafts.isEmpty())
        }
    }

    @Test fun olderSubmissionNeedsANoticeWhenOnlyTheNewerRequestHasAnEditor() {
        val earlier = SavedSession("chat", botProfile = "alpha", createKey = "first", pendingText = "原稿")
        val newer = earlier.copy(createKey = "second", updatedAt = 2L, nativePending = NativeCheckpoint())

        fun restored(key: String) =
            SessionState(key).apply {
                botProfile = "alpha"
                sessionId = "chat"
                lastCreateKey = key
            }
        val shared = restored("second")
        val targets = listOf(newer to shared)
        assertTrue(earlier.shadowedDraftEditor(targets) === shared)
        assertNull(newer.shadowedDraftEditor(targets))
        assertNull(earlier.copy(botProfile = "beta").shadowedDraftEditor(targets))
        assertNull(earlier.copy(localArchive = true).shadowedDraftEditor(targets))
        assertNull(earlier.copy(sid = "other").shadowedDraftEditor(targets))
        assertNull(earlier.shadowedDraftEditor(targets + (earlier to restored("first"))))
    }

    @Test fun whitespaceWithAnAttachmentSurvivesAnOlderCheckpointAndASave() {
        val draft = PendingDraft("  ", "request", slot = "request", botProfile = "alpha", native = true, attachments = listOf(image))
        val row = SavedSession("chat", botProfile = "alpha", createKey = draft.createKey, nativePending = draft.recoveryCheckpoint())
        assertEquals(draft.text, row.editsForReview(draft).single().text)
        val reopened = requireNotNull(decodeSavedSession(encodeSavedSession(row.copy(pendingText = draft.text))))
        assertTrue(draftAlreadySaved(draft, listOf(reopened)))
        assertEquals(draft.text, reopened.pendingText)
    }

    @Test fun retiringOnePartialCheckpointDoesNotReviveItOrDropOtherReceipts() {
        val partial = SavedSession("chat", botProfile = "alpha", createKey = "old", nativePending = NativeCheckpoint())
        val peer = partial.copy(createKey = "sibling", nativePending = NativeCheckpoint(admissionId = "verified"))
        val cleared = partial.copy(createKey = null, nativePending = null)
        val original = listOf(partial, peer)
        val retired = original.withoutReturnedCheckpoints(setOfNotNull(partial.returnedCheckpoint()))
        assertEquals(listOf(cleared, peer), retired)
        assertTrue(unionSessionLists(original, listOf(cleared, peer)).any { it.createKey == "old" })
        var previous = retired
        repeat(2) {
            val rows = unionSessionLists(previous, listOf(cleared, peer))
            previous = rows
            assertTrue(rows.none { it.createKey == "old" })
            assertEquals("verified", rows.single().nativePending?.admissionId)
        }
        val archive = cleared.copy(localArchive = true, unmovedDraftSlot = partial.localSlot)
        assertTrue(
            unionSessionLists(
                listOf(partial).withoutReturnedCheckpoints(setOfNotNull(partial.returnedCheckpoint())),
                listOf(archive),
            ).none {
                it.nativePending !=
                    null
            },
        )
        val replacement = partial.copy(nativePending = NativeCheckpoint(admissionId = "new"))
        val disk = listOf(replacement, partial.copy(pendingText = "later"), partial.copy(botProfile = "other"))
        assertEquals(disk, disk.withoutReturnedCheckpoints(setOfNotNull(partial.returnedCheckpoint(), replacement.returnedCheckpoint())))
    }

    @Test fun returningFromAnExistingSessionDoesNotRequireANewChatSlot() {
        val fault = StorageFault()
        val state = ChatState(ComposerDraftStore(fault))
        try {
            val session = state.trackSession("chat", "alpha")
            state.useSessionDraft(session)
            session.lastCreateKey = "ordinary"
            session.pendingText = "未发出"
            session.nativePending = NativeCheckpoint(attachments = listOf(image))
            val row =
                SavedSession(
                    "chat",
                    botProfile = "alpha",
                    createKey = "ordinary",
                    pendingText = session.pendingText,
                    nativePending = session.nativePending,
                )
            assertTrue(state.returnUnsubmittedExisting(session) { false })
            val returning = state.returnedDrafts.returningCheckpoints()
            assertEquals(setOf(row.returnedCheckpoint()), returning)
            assertNull(listOf(row).withoutReturnedCheckpoints(returning).single().nativePending)
            val unrelated = listOf(row.copy(pendingText = "其他内容"), row.copy(botProfile = "other"), row.copy(unmovedDraftSlot = "new"))
            assertEquals(unrelated, unrelated.withoutReturnedCheckpoints(returning))
        } finally {
            state.dispose()
        }
    }

    @Test fun revokedDraftsAreHiddenUntilTheSameBotAndPhysicalSessionAreAuthorized() {
        val s =
            SessionState("local").apply {
                botProfile = "a"
                sessionId = "same"
            }
        val rec =
            PendingRewindResend(
                "test",
                "a",
                "same",
                7,
                "request",
                "submit",
                0,
                1,
                "rewrite",
                listOf(image.id),
                RewindResendPhase.REWIND_CONFIRMED,
                localFiles =
                    listOf(
                        image.copy(sourceUri = "content://original"),
                    ),
            )
        val backing = SharedPreferencesRewindRecoveryStore(context)
        assertTrue(backing.save(rec))
        val c = context.controller()
        c.retainProfiles(setOf("a", "b"))
        c.saveRoutineReplyDraft("a", "same", "reply")
        c.saveRoutineReplyDraft("b", "same", "separate")
        val initial = requireNotNull(c.pendingRecoveryFor(s))
        assertEquals(listOf(image), initial.localFiles)
        assertNull(context.controller("other").pendingRecoveryFor(s))
        c.retainProfiles(setOf("b"))
        assertNull(c.pendingRecoveryFor(s))
        c.dismissPendingRecovery(s)
        c.saveRoutineReplyDraft("a", "same", "")
        assertEquals("", c.loadRoutineReplyDraft("a", "same"))
        assertEquals("separate", c.loadRoutineReplyDraft("b", "same"))
        c.retainProfiles(setOf("a", "b"))
        assertEquals(initial, c.pendingRecoveryFor(s))
        assertEquals("reply", c.loadRoutineReplyDraft("a", "same"))
        val sid = profileSessionKey("a", "same")
        c.evictParentSession(sid, listOf("local"))
        c.retainProfiles(emptySet())
        c.clearAll()
        val cold = context.controller()
        cold.retainProfiles(setOf("a", "b"))
        assertNull(cold.pendingRecoveryFor(s))
        assertEquals("", cold.loadRoutineReplyDraft("a", "same"))
        assertEquals("separate", cold.loadRoutineReplyDraft("b", "same"))
        cold.confirmPhysicalSessionAvailable(sid)
        assertEquals(initial, cold.pendingRecoveryFor(s))
        assertEquals("reply", cold.loadRoutineReplyDraft("a", "same"))
        cold.forgetDeletedSessions("a", setOf("same"))
        assertNull(backing.get(rec.key))
        assertEquals("", cold.loadRoutineReplyDraft("a", "same"))
    }

    @Test fun forbiddenProgressCheckKeepsTheExactUncertainSubmissionAndCannotFallBackToResend() =
        runBlocking {
            val backing = InMemoryRewindRecoveryStore()
            val coordinator = SessionWriteCoordinator(backing)
            for (phase in listOf(
                RewindResendPhase.REWIND_UNCONFIRMED,
                RewindResendPhase.SUBMIT_UNCONFIRMED,
            )) {
                val rec =
                    PendingRewindResend(
                        "test",
                        "a",
                        "same",
                        5,
                        "request",
                        "submit",
                        1,
                        2,
                        "pending",
                        emptyList(),
                        phase,
                    )
                backing.save(rec)
                val failure =
                    runCatching {
                        coordinator.inspectPendingRewindProgress(
                            rec.key,
                            verifyRewindApplied = { throw ApiException("forbidden", 403) },
                            verifySubmittedTurn = { throw ApiException("forbidden", 403) },
                        )
                    }.exceptionOrNull()
                assertEquals(403, (failure as ApiException).httpCode)
                assertEquals(rec, backing.get(rec.key))
                assertNull(resolvePendingRewindPrimaryAction(rec.toUiRecovery(), { fail() }))
                var checks = 0
                resolvePendingRewindPrimaryAction(rec.toUiRecovery(), {
                    fail()
                }, { checks++ })!!.invoke()
                assertEquals(1, checks)
            }
        }

    @Test fun oneBotRevokedWhileAnotherAndOfflineDirectoryKeepTheirOriginalQueueState() {
        val state = ChatState(store)
        val a = state.trackSession("same", "alpha")
        val b = state.trackSession("same", "beta")
        val c = state.trackSession("same", "gamma")
        a.saveComposer(waiting("a"), "draft", listOf(image))
        b.saveComposer(waiting("b"))
        c.saveComposer(waiting("c").pauseWaiting())
        val dormant = localSessionSlot("alpha", "dormant", false)
        store.save(dormant, waiting("other"), "")
        clearRevokedProfileHistory(state.sessions.values) {
            canDisplayBotProfile(it, null, false, false)
        }
        assertFalse(a.queue.paused)
        state.holdUnauthorizedQueues(setOf("beta", "gamma"))
        clearRevokedProfileHistory(state.sessions.values) { it != "alpha" }
        clearRevokedProfileHistory(state.sessions.values) { true }
        assertFalse(a.previewUnavailable)
        assertNull(a.queueDispatch(true, NativeSessionActivity.Idle))
        assertEquals("b", b.queueDispatch(true, NativeSessionActivity.Idle)?.head?.id)
        assertTrue(c.queue.paused)
        val fresh = ChatState(ComposerDraftStore(prefs))
        val restored = fresh.trackSession("same", "alpha")
        assertTrue(restored.queue.paused)
        assertEquals("draft", restored.input)
        assertEquals(listOf(image), restored.draftAttachments)
        assertTrue(store.readQueue(dormant).paused)
        assertFalse(fresh.trackSession("same", "beta").queue.paused)
        assertTrue(
            ChatState(ComposerDraftStore(context.getSharedPreferences("second-account", 0)))
                .trackSession("same", "alpha")
                .queue.entries
                .isEmpty(),
        )
    }

    @Test fun unavailableHistoryDropsAccessButRetainsIdentityAndFilesForReceiptOnlyChecks() {
        for (uncertain in listOf(false, true)) {
            val state = ChatState(store)
            val session = state.trackSession("chat", "alpha")
            session.lastCreateKey = "unique"
            session.pendingText = "draft"
            session.nativePending =
                NativeCheckpoint(attachments = listOf(image), maybeAccepted = uncertain)
            session.live = LiveTurn()
            session.messages = listOf(ChatMsg("user", listOf(Part.Text("private"))))
            session.saveComposer(waiting("other"))
            session.clearUnavailableHistory()
            session.clearUnavailableHistory()
            assertTrue(session.previewUnavailable)
            assertNull(session.live)
            assertTrue(session.messages.isEmpty())
            assertTrue(session.queue.paused)
            val snapshot = readSavedSessionIndex(prefs)
            val editor = prefs.edit()
            writeSavedSessionIndex(
                editor,
                sessionRowsForPersist(state.order, state.sessions),
                snapshot,
            )
            assertTrue(editor.commit())
            val disk = readSavedSessionIndex(prefs).entries.single()
            assertEquals("unique", disk.createKey)
            assertEquals("draft", disk.pendingText)
            assertEquals(listOf(image), disk.nativePending?.attachments)
            assertEquals(uncertain, disk.nativePending?.hasSubmissionRisk)
        }
    }

    private class StorageFault(
        val original: SharedPreferences = SectionGhFakeSharedPreferences(),
    ) : SharedPreferences by original {
        var writable = true
        var publishInMemory = false
        var attempts = 0

        override fun edit(): SharedPreferences.Editor {
            val nested = original.edit()
            return object : SharedPreferences.Editor by nested {
                override fun commit(): Boolean {
                    attempts++
                    if (!writable) {
                        if (publishInMemory) nested.commit()
                        return false
                    }
                    return nested.commit()
                }
            }
        }
    }

    @Test fun aRefusedTurnStaysEditableUntilBothIndexAndDraftHaveADurableReceipt() {
        for (publish in listOf(false, true)) {
            for (parallel in listOf(false, true)) {
                val fault = StorageFault()
                val disk = ComposerDraftStore(fault)
                val state = ChatState(disk)
                val editor = state.trackSession("a", "default")
                state.useSessionDraft(editor)
                val prior = ChatMsg("assistant", listOf(Part.Text("要引用的段落")), serverId = 7L)
                val reply = DraftReply("default", "a", requireNotNull(prior.selectedReply("要引用的段落")))
                val refused = NativeCheckpoint(attachments = listOf(image), reply = reply)
                val newFile = image.copy(id = "next")
                if (parallel) assertTrue(editor.saveComposer(ComposerQueue(), "后写的", listOf(newFile)))
                val recovered =
                    recoverUnsubmittedNativeTurn(
                        refused,
                        "one",
                        "  第一条  ",
                        editor.queue,
                        editor.input,
                        editor.draftAttachments,
                    )
                val returns = state.returnedDrafts
                returns.stage(editor, "one", NewChatDraft(recovered.queue, recovered.draft, recovered.files), recovered.notice)
                val before = fault.attempts
                fault.publishInMemory = publish
                fault.writable = false
                assertFalse(returns.commit(fault, disk) { it.putString("index", "cleared") })
                assertEquals(before + 2, fault.attempts)
                assertTrue(returns.waiting && editor.awaitingDraftCommit)
                assertEquals(SessionIssue.DraftStore, editor.queueFeedback?.issue)
                assertTrue(editor.queueNotice.orEmpty().contains("尚未保存"))
                assertFalse(editor.queueNotice.orEmpty().contains("已放回"))
                if (parallel) {
                    assertEquals("后写的", editor.input)
                    assertEquals(listOf(newFile), editor.draftAttachments)
                    assertTrue(editor.queue.paused)
                    val item = editor.queue.entries.single()
                    assertEquals("  第一条  ", item.text)
                    assertEquals(listOf(image), item.attachments)
                    assertEquals(reply, item.reply)
                } else {
                    assertEquals("  第一条  ", editor.input)
                    assertEquals(listOf(image), editor.draftAttachments)
                    assertEquals(reply, editor.queue.draftReply)
                }
                val failedRevision = fault.getString("delivery-revision", null)
                if (publish) assertNotNull(failedRevision)
                if (parallel) editor.input += "编辑"
                assertTrue(editor.awaitingDraftCommit)
                fault.writable = true
                assertTrue(returns.commit(fault, disk) { it.putString("index", "cleared") })
                assertFalse(returns.waiting || editor.awaitingDraftCommit)
                assertNull(editor.queueFeedback)
                assertEquals("cleared", fault.getString("index", null))
                assertTrue(!fault.getString("delivery-revision", null).isNullOrEmpty())
                assertTrue(failedRevision != fault.getString("delivery-revision", null))
                val fresh = ComposerDraftStore(fault)
                assertEquals(editor.input, fresh.read(editor.composerSlot))
                assertEquals(editor.queue, fresh.readQueue(editor.composerSlot))
                assertEquals(editor.draftAttachments, fresh.readAttachments(editor.composerSlot))
                state.dispose()
            }
        }
    }

    @Test fun anOffscreenRejectedFirstMessageSurvivesFailedWritesAndSwitchingBots() {
        val fault = StorageFault()
        val disk = ComposerDraftStore(fault)
        val state = ChatState(disk)
        val drafts =
            listOf(
                PendingDraft("原问题", "one", 5L, "one", true, listOf(image), "alpha"),
                PendingDraft("其他", "two", 4L, "two", true, emptyList(), "beta"),
            )
        fault.original
            .edit()
            .putString(KEY_DRAFT, encodeDraftTable(drafts).toString())
            .commit()
        val pending = state.restoreSubmission("one", "alpha")
        state.newChatFor("alpha").input = "后来单独写的"
        val other = state.newChatFor("beta")
        fault.writable = false
        assertFalse(
            state.returnUnsubmittedNewSession(
                pending,
                "one",
                pending.queue,
                "建聊期间的输入",
                emptyList(),
                "已放回",
                fault,
                unsentTurn = QueuedPrompt("one", "原问题", listOf(image)),
            ),
        )
        assertTrue(state.current === other)
        val editor = state.newChatFor("alpha")
        assertEquals("后来单独写的", editor.input)
        assertEquals(
            setOf("原问题", "建聊期间的输入"),
            editor.queue.entries
                .map { it.text }
                .toSet(),
        )
        assertTrue(editor.queue.paused && editor.queue.entries.all { it.draftOnly })
        assertEquals(SessionIssue.DraftStore, editor.queueFeedback?.issue)
        assertFalse(state.returnedDrafts.commit(fault, disk) {})
        assertEquals(drafts, readDraftTableWithout(fault, ""))
        state.newChatFor("beta")
        assertTrue(editor === state.newChatFor("alpha"))
        fault.writable = true
        assertTrue(state.returnedDrafts.commit(fault, disk) {})
        assertEquals(listOf(drafts.last()), readDraftTableWithout(fault, ""))
        val reopened = ChatState(ComposerDraftStore(fault)).newChatFor("alpha")
        assertEquals(editor.input, reopened.input)
        assertEquals(editor.queue, reopened.queue)
        assertEquals(
            listOf(image),
            reopened.queue.entries
                .single { it.text == "原问题" }
                .attachments,
        )
        state.dispose()
    }

    @Test fun sixOldFirstMessagesSurviveAndOnlyTheTransferredEntryIsRemoved() {
        val drafts =
            List(6) { i ->
                PendingDraft(
                    "同一句",
                    "key$i",
                    1L + i,
                    "key$i",
                    true,
                    listOf(image.copy(id = "file$i")),
                    "alpha",
                )
            }
        prefs.edit().putString(KEY_DRAFT, encodeDraftTable(drafts).toString()).commit()
        val now = 5L * 24 * 60 * 60 * 1000
        assertEquals(drafts.reversed(), readDraftTableWithout(prefs, "", now))
        val state = ChatState(store)
        val current = state.newChatFor("alpha")
        current.input = "another draft"
        val s = state.restoreSubmission("key5", "alpha")
        val newest = drafts.last()
        assertTrue(
            state.returnUnsubmittedNewSession(
                s,
                newest.createKey,
                s.queue,
                s.input,
                s.draftAttachments,
                "核对",
                prefs,
                now,
                QueuedPrompt(newest.createKey, newest.text, newest.attachments),
            ),
        )
        assertEquals(drafts.dropLast(1).reversed(), readDraftTableWithout(prefs, "", now))
        val cold = ChatState(ComposerDraftStore(prefs)).newChatFor("alpha")
        assertEquals("another draft", cold.input)
        assertTrue(cold.draftAttachments.isEmpty())
        assertTrue(cold.queue.paused)
        assertEquals(
            newest.attachments,
            cold.queue.entries
                .single()
                .attachments,
        )
        assertEquals(6, retainedComposerAttachmentIds(prefs.all).count { it.startsWith("file") })
    }

    @Test fun bubbleRefusalAndUnconfirmedInterjectionCannotAppendToTheMainComposer() {
        val checkpoint = NativeCheckpoint.decode(NativeCheckpoint(separateDraft = true).encode())
        val recovered =
            recoverUnsubmittedNativeTurn(
                checkpoint,
                "bubble",
                "follow-up",
                ComposerQueue(),
                "main",
                listOf(image),
            )
        assertEquals("main", recovered.draft)
        assertEquals(listOf(image), recovered.files)
        assertTrue(recovered.queue.paused)
        assertEquals(
            "follow-up",
            recovered.queue.entries
                .single()
                .text,
        )
        val staged =
            ComposerQueue(
                steering = SteeringPrompt(QueuedPrompt("bubble", "follow-up", fromBubble = true), 0),
            )
        for (status in listOf(SteerDelivery.Unknown, SteerDelivery.Rejected)) {
            val result = ComposerQueue.decode(staged.encode()).settleSteer(status, "main")
            assertEquals("main", result.draft)
            assertTrue(result.queue.paused)
            assertEquals(
                "bubble",
                result.queue.entries
                    .single()
                    .id,
            )
            assertEquals(status == SteerDelivery.Unknown, result.queue.awaitingReview)
        }
    }

    @Test fun unknownSteerNeedsAnExplicitReviewBeforeResumeEvenAfterProcessDeath() {
        for (index in listOf(null, 0)) {
            val prompt = QueuedPrompt("steer", "after the deadline")
            val transfer = SteeringPrompt(prompt, index)
            val saved = ComposerQueue(steering = transfer)
            assertTrue(store.save("new", saved, ""))
            val state = ChatState(store).apply { logged = true }
            val restored = state.composer
            assertEquals("", restored.input)
            assertTrue(restored.queue.awaitingReview)
            assertTrue(restored.messages.isEmpty())
            val cold = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
            val session = cold.composer
            val resumed = mutableListOf<QueuedPrompt>()
            val actions = composerQueueActions(cold, session, { resumed += it })
            actions.resume(prompt.id)
            actions.toComposer(prompt.id)
            actions.edit(prompt.id, "changed")
            assertTrue(resumed.isEmpty())
            assertEquals("", session.input)
            assertEquals(prompt.copy(uncertain = true), session.queue.entries.single())
            actions.reviewed(prompt.id)
            assertTrue(session.queue.paused)
            assertTrue(resumed.isEmpty())
            actions.resume(prompt.id)
            assertEquals(listOf(prompt), resumed)
        }
    }

    @Test fun recoveredBubblesCannotSendInBackgroundOrBorrowAnotherDraft() {
        val pending = NativeCheckpoint(separateDraft = true)
        val refused =
            recoverUnsubmittedNativeTurn(
                pending,
                "bubble",
                "追问",
                ComposerQueue(),
                "草稿",
                listOf(image),
            )
        val staged =
            ComposerQueue(
                steering = SteeringPrompt(QueuedPrompt("bubble", "追问", fromBubble = true), 0),
            )
        val unknown =
            ComposerQueue
                .decode(
                    staged.encode(),
                ).settleSteer(SteerDelivery.Unknown, "")
                .queue
                .reviewed("bubble")
        for (queue in listOf(refused.queue, unknown)) {
            assertTrue(store.save("new", queue, "", listOf(image)))
            val chat = ChatState(ComposerDraftStore(prefs)).composer
            assertFalse(
                chat.queue.entries
                    .single()
                    .fromBubble,
            )
            assertTrue(
                chat.queue.entries
                    .single()
                    .separateDraft,
            )
            chat.returnPrompt("bubble")
            assertEquals("", chat.input)
            assertEquals(listOf(image), chat.draftAttachments)
            assertEquals(1, chat.queue.entries.size)
            chat.saveComposer(chat.queue, "", emptyList())
            chat.returnPrompt("bubble")
            assertEquals("追问", chat.input)
            assertTrue(chat.queue.entries.isEmpty())
        }
    }

    @Test fun rejectingASteerAfterSelectingNewFilesNeverAttachesTheOldTextToThoseFiles() {
        val item = QueuedPrompt("text", "old message")
        val queue = ComposerQueue(steering = SteeringPrompt(item, null))
        val result = queue.settleSteer(SteerDelivery.Rejected, "", hasDraftFiles = true)
        assertEquals("", result.draft)
        assertTrue(result.queue.paused)
        assertEquals(item.copy(separateDraft = true), result.queue.entries.single())
    }

    @Test fun clearingTheOrdinaryQueueCannotDeleteARecoveredDraftOrAnUnknownReceipt() {
        val ordinary = QueuedPrompt("waiting", "排队")
        val saved = ordinary.copy(id = "draft", draftOnly = true, attachments = listOf(image))
        val unconfirmed = ordinary.copy(id = "hold", uncertain = true)
        val queue = ComposerQueue(listOf(saved, ordinary, unconfirmed), paused = true)
        assertTrue(store.save("new", queue, "输入"))
        val chat = ChatState(store).composer
        assertEquals(1, chat.queue.clearableCount)
        assertTrue(chat.clearPausedQueue(chat.queue))
        assertEquals("输入", chat.input)
        assertEquals(listOf(saved, unconfirmed), chat.queue.entries)
        assertTrue(chat.queue.paused)
        assertFalse(chat.clearPausedQueue(chat.queue))
        assertEquals(chat.queue, ChatState(ComposerDraftStore(prefs)).composer.queue)
    }

    @Test fun theOpenBubbleFollowsItsOwnNewChatThroughPendingAndConfirmedIds() {
        val state = ChatState(store)
        val original = state.newChatFor("iris")
        val bubble = BubbleDraft().apply { bind(requireNotNull(state.bubbleDraftFor(original))) }
        bubble.text = "第一份"
        original.lastCreateKey = "first"
        state.followSubmission(original)
        val next = state.newChatFor("iris")
        val fresh = requireNotNull(state.bubbleDraftFor(next))
        assertNull(fresh.read())
        assertTrue(fresh.update("另一份", sync = true))
        bubble.text = "等待会话"
        assertNull(bubble.failure)
        assertEquals("等待会话", state.bubbleDraftFor(original)?.read()?.text)
        original.sessionId = "confirmed"
        state.useSessionDraft(original)
        bubble.text = "只回原会话"
        assertNull(bubble.failure)
        val cold = ComposerDraftStore(prefs)
        assertEquals("只回原会话", cold.bubble("iris", "confirmed").read()?.text)
        assertEquals("另一份", cold.bubble("iris", null).read()?.text)
        assertNull(cold.bubble("lily", "confirmed").read())
        original.detachDraft()
        bubble.text = "过期窗口"
        assertNotNull(bubble.failure)
        assertEquals("另一份", cold.bubble("iris", null).read()?.text)
    }

    @Test fun aRejectedNewConversationPreservesBothBubbleEditsAndKeepsUnknownDeliveryDistinct() {
        val state = ChatState(store)
        val first = state.newChatFor("iris")
        first.lastCreateKey = "first"
        state.followSubmission(first)
        val pending = requireNotNull(state.bubbleDraftFor(first))
        assertTrue(pending.update("核对后处理", sending = true, sync = true))
        val next = state.newChatFor("iris")
        next.input = "普通输入"
        assertTrue(requireNotNull(state.bubbleDraftFor(next)).update("新气泡", sync = true))
        assertTrue(
            state.returnUnsubmittedNewSession(
                first,
                "first",
                first.queue,
                "",
                emptyList(),
                "",
                prefs,
            ),
        )
        val cold = ChatState(ComposerDraftStore(prefs))
        val chat = cold.newChatFor("iris")
        assertEquals("新气泡", cold.bubbleDraftFor(chat)?.read()?.text)
        assertEquals("普通输入", chat.input)
        val held = chat.queue.entries.single()
        assertTrue(held.uncertain && held.draftOnly && held.separateDraft)
        assertFalse(held.fromBubble)
        assertEquals("核对后处理", held.text)
        assertFalse(pending.update("", sync = true))
        chat.returnPrompt(held.id)
        assertEquals("普通输入", chat.input)
        assertTrue(chat.queue.awaitingReview)
    }
}
