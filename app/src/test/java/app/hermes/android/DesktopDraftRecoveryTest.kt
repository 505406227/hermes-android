package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A durable file is insufficient if no saved conversation can reopen its editor after a cold start. */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopDraftRecoveryTest {
    @get:Rule val files = TemporaryFolder()

    @Before
    fun prepare() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun close() = Dispatchers.resetMain()

    private val storage = AccountStorageScope.registered("account-" + "c".repeat(43))
    private val first = ComposerAttachment("one", "note.jpg", "image/jpeg", 101)
    private val second = first.copy(id = "two", name = "newer.jpg")
    private val pending = QueuedPrompt("queued", "follow-up")
    private val held = ComposerQueue(listOf(pending), paused = true)

    @Test
    fun successfulReplacementKeepsEveryEditReachableExactlyOnce() {
        exercise(restored = true, fail = false, occupied = false)
        exercise(restored = false, fail = false, occupied = true)
    }

    @Test
    fun theFirstIndexWriteAfterAFailedRebindKeepsTheSourceReachableBeforeAnyRetry() {
        exercise(restored = true, fail = true, occupied = false)
    }

    @Test
    fun aFailedRebindCannotDropTheOnlyDraftIndexWhileRestoreIsStillRunning() {
        exercise(restored = false, fail = true, occupied = true)
        exercise(restored = false, fail = true, occupied = false)
    }

    @Test
    fun anActiveAttachmentAlsoPreservesTheNextDraftOnASingleFailedWrite() {
        exercise(restored = true, fail = true, occupied = false, attachingForSend = true)
    }

    private fun exercise(
        restored: Boolean,
        fail: Boolean,
        occupied: Boolean,
        attachingForSend: Boolean = false,
    ) {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val prefs = storage.chatPreferences(device)
        val state = ChatState(store).apply { logged = true }
        val target = localSessionSlot("writer", "durable", false)
        val editor = state.trackSession("runtime", "writer").apply { storedSessionId = "durable" }
        state.currentKey = editor.key
        val oldSlot = editor.composerSlot

        fun saveIndex() {
            val snapshot = readSavedSessionIndex(prefs)
            val rows =
                persistPlan(
                    restored,
                    snapshot.diskHasEntries,
                    snapshot.entries,
                    sessionRowsForPersist(state.order, state.sessions),
                    state.sessions.values.mapNotNullTo(mutableSetOf()) { it.replacedDesktopRow },
                ) ?: return
            val edit = prefs.edit()
            writeSavedSessionIndex(edit, rows, snapshot)
            assertTrue(edit.commit())
        }

        try {
            assertTrue(editor.saveComposer(held, "first edit", listOf(first)))
            if (occupied) {
                // The durable editor is on disk but not yet restored when its old runtime alias attaches.
                check(!restored)
                assertTrue(store.save(target, ComposerQueue(), "second edit", listOf(second)))
                val disk = SavedSession("durable", botProfile = "writer", historySid = "durable")
                val edit = prefs.edit()
                writeSavedSessionIndex(edit, listOf(disk), readSavedSessionIndex(prefs))
                assertTrue(edit.commit())
            }
            saveIndex()
            val initial = device.reboot()
            val saved = readSavedSessionIndex(storage.chatPreferences(initial)).entries.map { it.localSlot }.toSet()
            assertEquals(if (occupied) setOf(target, oldSlot) else setOf(oldSlot), saved)
            val before = ComposerDraftStore(initial, storage)
            assertEquals("first edit", before.read(oldSlot))
            if (occupied) assertEquals("second edit", before.read(target))

            val attachment = NativeAttachment("next-runtime", "durable", JSONObject(), NativeChatContract.PlainDesktop)
            if (attachingForSend) {
                // Simulate the next edit made while the previous, distinct message is being submitted.
                editor.pendingText = "prior submission"
                editor.nativePending = NativeCheckpoint()
                if (fail) device.failures = 1
                editor.useNativeAttachmentIdentity(attachment)
            } else {
                if (fail) device.failures = 100
                editor.useDirectoryAttachment(attachment)
            }
            state.useSessionDraft(editor)
            device.failures = 0
            // The next ordinary lifecycle save must be safe, even if the app is killed before the retry.
            saveIndex()
            val cold = device.reboot()
            val reopened = ComposerDraftStore(cold, storage)
            val reachable = readSavedSessionIndex(storage.chatPreferences(cold)).entries.map { it.localSlot }
            val edits = mutableListOf<Pair<String, List<ComposerAttachment>>>()
            val followUps = mutableListOf<QueuedPrompt>()
            for (slot in reachable) {
                if (reopened.read(slot).isNotEmpty()) edits += reopened.read(slot) to reopened.readAttachments(slot)
                val queue = reopened.readQueue(slot)
                if (queue.entries.isNotEmpty()) assertTrue(queue.paused || queue.awaitingReview)
                for (prompt in queue.entries) {
                    if (prompt.draftOnly) edits += prompt.text to prompt.attachments else followUps += prompt
                }
            }
            val expected = mutableListOf("first edit" to listOf(first))
            if (occupied) expected += "second edit" to listOf(second)
            assertEquals(expected, edits.sortedBy { it.first })
            assertEquals(listOf(pending), followUps)
        } finally {
            state.dispose()
        }
    }

    @Test
    fun pendingSubmissionSlotCannotBecomeAServerSessionIdWhenTheFirstMoveFails() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val state = ChatState(ComposerDraftStore(device, storage)).apply { logged = true }
        try {
            val editor = state.restoreSubmission("a".repeat(32), "writer")
            assertTrue(editor.saveComposer(ComposerQueue(), "next edit", listOf(first)))
            val originalSlot = editor.composerSlot
            editor.useNativeAttachmentIdentity(NativeAttachment("real", "real", JSONObject()))
            device.failures = 1
            state.useSessionDraft(editor)
            device.failures = 0
            val saved = sessionRowsForPersist(state.order, state.sessions).single()
            assertEquals("real", saved.sid)
            val destination = localSessionSlot("writer", "real", false)
            assertTrue(saved.localSlot == originalSlot || saved.localSlot == destination)
            assertEquals(editor.composerSlot, saved.localSlot)
            val prefs = storage.chatPreferences(device)
            val edit = prefs.edit()
            writeSavedSessionIndex(edit, listOf(saved), readSavedSessionIndex(prefs))
            assertTrue(edit.commit())
            val cold = device.reboot()
            val row = readSavedSessionIndex(storage.chatPreferences(cold)).entries.single()
            assertEquals("real", row.sid)
            assertEquals(saved.localSlot, row.localSlot)
            val reopened = ComposerDraftStore(cold, storage)
            assertEquals("next edit", reopened.read(row.localSlot))
            assertEquals(listOf(first), reopened.readAttachments(row.localSlot))
            assertEquals("next edit", editor.input)
            assertEquals(listOf(first), editor.draftAttachments)
        } finally {
            state.dispose()
        }
    }
}
