package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReturnedDraftsObservabilityTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private class FaultingPrefs(
        private val onCommit: (attempt: Int) -> Boolean = { true },
    ) : SharedPreferences {
        private val delegate = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        var commitAttempts = 0
            private set

        override fun getAll(): MutableMap<String, *> = delegate.all

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = delegate.getString(key, defValue)

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = delegate.getStringSet(key, defValues)

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = delegate.getInt(key, defValue)

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = delegate.getLong(key, defValue)

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = delegate.getFloat(key, defValue)

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = delegate.getBoolean(key, defValue)

        override fun contains(key: String?): Boolean = delegate.contains(key)

        override fun edit(): SharedPreferences.Editor {
            val base = delegate.edit()
            return object : SharedPreferences.Editor by base {
                override fun commit(): Boolean {
                    val attempt = ++commitAttempts
                    return if (onCommit(attempt)) base.commit() else false
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = delegate.registerOnSharedPreferenceChangeListener(listener)

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = delegate.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun stageDraft(
        returned: ReturnedDrafts,
        editor: SessionState,
        submission: String = "sub-1",
    ) {
        returned.stage(
            editor = editor,
            submission = submission,
            draft = NewChatDraft(ComposerQueue(), "keep-this-draft", emptyList()),
            notice = "已放回",
        )
    }

    @Test
    fun commitRevocationDetailedDistinguishesUpdateExceptionFromCommitFailures() {
        val updateError = IllegalStateException("invariant-boom")
        var updateCalls = 0
        val updatePrefs = FaultingPrefs()
        val updateResult =
            updatePrefs.commitRevocationDetailed {
                updateCalls++
                throw updateError
            }
        assertEquals(1, updateCalls)
        assertEquals(0, updatePrefs.commitAttempts)
        assertTrue(updateResult is RevocationCommitResult.Failed)
        updateResult as RevocationCommitResult.Failed
        assertEquals(RevocationCommitFailure.UpdateFailed, updateResult.reason)
        assertSame(updateError, updateResult.cause)

        val rejectedPrefs = FaultingPrefs(onCommit = { false })
        val rejectedResult = rejectedPrefs.commitRevocationDetailed { putString("k", "v") }
        assertEquals(2, rejectedPrefs.commitAttempts)
        assertEquals(
            RevocationCommitResult.Failed(RevocationCommitFailure.WriteRejected, null),
            rejectedResult,
        )

        val commitError = IllegalStateException("io-boom")
        val commitThrowPrefs = FaultingPrefs(onCommit = { throw commitError })
        val commitThrowResult = commitThrowPrefs.commitRevocationDetailed { putString("k", "v") }
        assertEquals(2, commitThrowPrefs.commitAttempts)
        assertTrue(commitThrowResult is RevocationCommitResult.Failed)
        commitThrowResult as RevocationCommitResult.Failed
        assertEquals(RevocationCommitFailure.CommitFailed, commitThrowResult.reason)
        assertSame(commitError, commitThrowResult.cause)

        // If attempt 1 throws and attempt 2 returns false, report the latest attempt's failure kind.
        val mixedPrefs =
            FaultingPrefs(
                onCommit = { attempt ->
                    if (attempt == 1) throw commitError else false
                },
            )
        val mixedResult = mixedPrefs.commitRevocationDetailed { putString("k", "v") }
        assertEquals(2, mixedPrefs.commitAttempts)
        assertEquals(
            RevocationCommitResult.Failed(RevocationCommitFailure.WriteRejected, null),
            mixedResult,
        )

        val cancelInUpdate = CancellationException("cancel-update")
        assertSame(
            cancelInUpdate,
            assertThrows(CancellationException::class.java) {
                FaultingPrefs().commitRevocationDetailed { throw cancelInUpdate }
            },
        )
        val cancelInCommit = CancellationException("cancel-commit")
        assertSame(
            cancelInCommit,
            assertThrows(CancellationException::class.java) {
                FaultingPrefs(onCommit = { throw cancelInCommit }).commitRevocationDetailed { putString("k", "v") }
            },
        )
    }

    @Test
    fun returnedDraftsDistinguishesDiskFailureInvariantViolationsAndStoreMismatch() {
        val faults = mutableListOf<ReturnedDraftCommitFault>()
        var writable = false
        val prefs = FaultingPrefs(onCommit = { writable })
        val store = ComposerDraftStore(prefs)
        val state = ChatState(store)
        val returned = ReturnedDrafts(onCommitFault = faults::add)
        try {
            val editor = state.newChatFor("alpha")
            stageDraft(returned, editor)

            // 1. Disk write rejected keeps waiting=true and reports the storage warning.
            assertFalse(returned.commit(prefs, store) {})
            assertTrue(returned.waiting)
            assertEquals(ReturnedDraftCommitOutcome.DiskWriteFailed, returned.lastCommitOutcome)
            assertEquals("disk_write_rejected", returned.lastCommitFault?.detail)
            val diskNoticeText = editor.queueFeedback?.text
            assertEquals(SessionIssue.DraftStore, editor.queueFeedback?.issue)
            assertEquals("returned", editor.queueFeedback?.operation)
            assertTrue(diskNoticeText?.contains("存储") == true)

            // 2. IllegalStateException thrown inside writeIndex is NOT retried and updates warning.
            writable = true
            var indexCalls = 0
            val indexOutcome =
                returned.commitWithOutcome(prefs, store) {
                    indexCalls++
                    throw IllegalStateException("private-draft-text-must-not-leak")
                }
            assertEquals(1, indexCalls)
            assertEquals(ReturnedDraftCommitOutcome.InvariantViolation, indexOutcome)
            assertEquals("update_exception:IllegalStateException", returned.lastCommitFault?.detail)
            assertFalse(returned.lastCommitFault?.detail?.contains("private-draft") == true)
            assertTrue(returned.waiting)
            val invariantNoticeText = editor.queueFeedback?.text
            assertNotEquals(diskNoticeText, invariantNoticeText)
            assertFalse(invariantNoticeText?.contains("存储") == true)

            // 3. Mismatched editor profile/slot triggers editor_binding_mismatch.
            editor.botProfile = "beta"
            val bindingOutcome = returned.commitWithOutcome(prefs, store) {}
            assertEquals(ReturnedDraftCommitOutcome.InvariantViolation, bindingOutcome)
            assertEquals("editor_binding_mismatch", returned.lastCommitFault?.detail)
            assertTrue(returned.waiting)
            editor.botProfile = "alpha"

            // 4. Cross-store mismatch fails closed with StoreMismatch without invoking writeIndex.
            val otherStore = ComposerDraftStore(FaultingPrefs())
            var mismatchIndexCalled = false
            val mismatchOutcome =
                returned.commitWithOutcome(prefs, otherStore) {
                    mismatchIndexCalled = true
                }
            assertFalse(mismatchIndexCalled)
            assertEquals(ReturnedDraftCommitOutcome.StoreMismatch, mismatchOutcome)
            assertEquals("store_mismatch", returned.lastCommitFault?.detail)
            assertTrue(returned.waiting)

            // 5. Detached editor triggers composer_checkpoint_missing.
            editor.detachDraft()
            val checkpointOutcome = returned.commitWithOutcome(prefs, store) {}
            assertEquals(ReturnedDraftCommitOutcome.InvariantViolation, checkpointOutcome)
            assertEquals("composer_checkpoint_missing", returned.lastCommitFault?.detail)
            assertTrue(returned.waiting)

            assertEquals(
                listOf(
                    ReturnedDraftCommitOutcome.DiskWriteFailed,
                    ReturnedDraftCommitOutcome.InvariantViolation,
                    ReturnedDraftCommitOutcome.InvariantViolation,
                    ReturnedDraftCommitOutcome.StoreMismatch,
                    ReturnedDraftCommitOutcome.InvariantViolation,
                ),
                faults.map { it.outcome },
            )

            // 6. Successful commit clears fault state and waiting flag.
            val recoveredReturned = ReturnedDrafts(onCommitFault = faults::add)
            val freshEditor = state.newChatFor("gamma")
            stageDraft(recoveredReturned, freshEditor, submission = "sub-2")
            assertEquals(
                ReturnedDraftCommitOutcome.InvariantViolation,
                recoveredReturned.commitWithOutcome(prefs, store) { throw IllegalStateException("once") },
            )
            assertEquals(ReturnedDraftCommitOutcome.Committed, recoveredReturned.commitWithOutcome(prefs, store) {})
            assertEquals(ReturnedDraftCommitOutcome.Committed, recoveredReturned.lastCommitOutcome)
            assertNull(recoveredReturned.lastCommitFault)
            assertFalse(recoveredReturned.waiting)

            // 7. Detach clears stale diagnostic state.
            returned.detach()
            assertNull(returned.lastCommitOutcome)
            assertNull(returned.lastCommitFault)
        } finally {
            state.dispose()
        }
    }

    @Test
    fun returnedDraftsClassifiesUpdateCausesDefaultsWarnToDiskAndIsolatesFaultyObserver() {
        val prefs = FaultingPrefs()
        val store = ComposerDraftStore(prefs)
        val state = ChatState(store)
        try {
            val editor = state.newChatFor("delta")
            val returned =
                ReturnedDrafts(
                    onCommitFault = { throw IllegalStateException("observer-boom") },
                )
            stageDraft(returned, editor, submission = "sub-arg")

            // IllegalArgumentException inside update is an InvariantViolation and a faulty observer
            // must not prevent warn(outcome) from surfacing the notice.
            var argCalls = 0
            val argOutcome =
                returned.commitWithOutcome(prefs, store) {
                    argCalls++
                    throw IllegalArgumentException("bad-arg")
                }
            assertEquals(1, argCalls)
            assertEquals(ReturnedDraftCommitOutcome.InvariantViolation, argOutcome)
            assertEquals("update_exception:IllegalArgumentException", returned.lastCommitFault?.detail)
            assertTrue(editor.queueFeedback?.text?.contains("状态异常") == true)

            // No-arg warn() must default to DiskWriteFailed instead of reusing prior InvariantViolation.
            returned.warn()
            assertTrue(editor.queueFeedback?.text?.contains("存储") == true)

            // IOException inside update stays classified as DiskWriteFailed.
            val ioOutcome =
                returned.commitWithOutcome(prefs, store) {
                    throw IOException("disk-io")
                }
            assertEquals(ReturnedDraftCommitOutcome.DiskWriteFailed, ioOutcome)
            assertEquals("update_exception:IOException", returned.lastCommitFault?.detail)
            assertTrue(editor.queueFeedback?.text?.contains("存储") == true)

            // CancellationException thrown by the fault observer must still propagate.
            val cancel = CancellationException("cancel-observer")
            val cancellingReturned = ReturnedDrafts(onCommitFault = { throw cancel })
            val cancelEditor = state.newChatFor("epsilon")
            stageDraft(cancellingReturned, cancelEditor, submission = "sub-cancel")
            assertSame(
                cancel,
                assertThrows(CancellationException::class.java) {
                    cancellingReturned.commitWithOutcome(prefs, store) {
                        throw IllegalArgumentException("trigger-fault")
                    }
                },
            )
        } finally {
            state.dispose()
        }
    }
}
