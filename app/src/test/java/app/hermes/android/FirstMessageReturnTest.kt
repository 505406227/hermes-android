package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FirstMessageReturnTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private class Storage(
        private val publish: Boolean,
        private val data: SharedPreferences = ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
    ) : SharedPreferences by data {
        var writable = true

        override fun edit(): SharedPreferences.Editor {
            val editor = data.edit()
            return object : SharedPreferences.Editor by editor {
                override fun commit(): Boolean = (writable || publish) && editor.commit() && writable
            }
        }
    }

    private class Attempt(
        val prefs: Storage,
    ) {
        var writable by prefs::writable
        val disk = ComposerDraftStore(prefs)
        val state = ChatState(disk)
        val editor = state.newChatFor("rose")
        val first = PendingDraft("第一份", "request", slot = "request", botProfile = "rose", native = true)
        val next = first.copy(text = "第二份")

        fun put(row: PendingDraft) {
            assertTrue(prefs.edit().putString(KEY_DRAFT, encodeDraftTable(listOf(row)).toString()).commit())
        }

        fun recover(
            row: PendingDraft,
            textOnly: Boolean = false,
        ): Boolean {
            val session = state.restoreSubmission(row.createKey, row.botProfile)
            return state.returnUnsubmittedNewSession(
                session,
                row.createKey,
                ComposerQueue(),
                if (textOnly) row.text else "",
                emptyList(),
                "待核对",
                prefs,
                unsentTurn = if (textOnly) null else QueuedPrompt(row.createKey, row.text),
            )
        }

        fun assertBothSaved() {
            assertEquals("已修改", editor.input)
            val rows = editor.queue.entries
            assertEquals(listOf(next.text), rows.map { it.text })
            assertTrue(rows.single().draftOnly)
            assertTrue(readDraftTableWithout(prefs, "").isEmpty())
            assertFalse(editor.awaitingDraftCommit)
            assertFalse(state.returnedDrafts.waiting)
            val reopened = ComposerDraftStore(prefs)
            assertEquals(editor.input, reopened.read(editor.composerSlot))
            assertEquals(editor.queue, reopened.readQueue(editor.composerSlot))
        }

        fun assertLatestOnly(text: String) {
            assertEquals(text, editor.input)
            assertTrue(editor.queue.entries.isEmpty())
            assertFalse(editor.awaitingDraftCommit)
            assertFalse(state.returnedDrafts.waiting)
            val reopened = ComposerDraftStore(prefs)
            assertEquals(text, reopened.read(editor.composerSlot))
            assertTrue(reopened.readQueue(editor.composerSlot).entries.isEmpty())
        }
    }

    private fun attempt(check: Attempt.() -> Unit) {
        for (publish in listOf(false, true)) {
            val attempt = Attempt(Storage(publish))
            try {
                attempt.check()
            } finally {
                attempt.state.dispose()
            }
        }
    }

    @Test fun failedReturnWithoutAPendingRowRetriesTheEditInsteadOfTheOriginal() {
        for (latest in listOf("已修改", "", "第一份")) {
            attempt {
                writable = false
                assertFalse(recover(first))
                assertEquals(first.text, editor.input)
                assertTrue(state.returnedDrafts.waiting)
                editor.input = latest
                writable = true
                assertTrue(recover(first))
                assertLatestOnly(latest)
            }
        }
    }

    @Test fun replayWhileAnotherSubmissionOwnsTheSlotLeavesItsDraftUntouched() =
        attempt {
            put(first)
            writable = false
            assertFalse(recover(first))
            editor.input = "已修改"
            writable = true
            put(next)
            assertTrue(recover(first))
            assertEquals(listOf(next), readDraftTableWithout(prefs, ""))
            assertLatestOnly("已修改")
            assertTrue(recover(next))
            assertBothSaved()
        }

    @Test fun pendingTextWithoutATurnDoesNotComeBackAfterTheUserClearsIt() =
        attempt {
            writable = false
            assertFalse(recover(first, textOnly = true))
            editor.input = ""
            writable = true
            assertTrue(recover(first, textOnly = true))
            assertLatestOnly("")
        }

    @Test fun replacementWithTheSameKeyCanCommitBothEditsAndFinishTheTransfer() =
        attempt {
            put(first)
            writable = false
            assertFalse(recover(first))
            editor.input = "已修改"
            writable = true
            put(next)
            assertTrue(recover(next))
            assertBothSaved()
        }

    @Test fun twoFailedTransfersToTheSameSlotCanBeCommittedByRetryingTheFirst() =
        attempt {
            put(first)
            writable = false
            assertFalse(recover(first))
            editor.input = "已修改"
            writable = true
            put(next)
            writable = false
            assertFalse(recover(next))
            writable = true
            assertTrue(recover(first))
            assertBothSaved()
        }
}
