package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalSelectionRebuildTest {
    private val jobs =
        listOf(
            ApprovalJobInfo(index = 7, name = "job-a", summary = "run a"),
            ApprovalJobInfo(index = 23, name = "job-b", summary = "run b"),
        )

    private fun key(
        account: String = "acct-1",
        profile: String = "bot-a",
        sessionId: String = "sid-1",
        turnId: String = "turn-1",
        requestId: String = "req-1",
        jobList: List<ApprovalJobInfo> = jobs,
    ) = ApprovalJobSelectionKey.of(
        ApprovalReviewContext(
            botName = profile,
            botProfile = profile,
            sessionLabel = "S1",
            sessionId = sessionId,
            accountKey = account,
            turnId = turnId,
        ),
        Part.Approval(
            requestId = requestId,
            command = "batch",
            description = "run jobs",
            choices = listOf("once", "deny"),
            jobs = jobList,
        ),
    )!!

    @Test
    fun retainedStoreIsolatesKeysDefaultsEmptyOnRestoreAndClearsOnRetire() {
        val store = ApprovalJobSelectionStore()
        val k = key()
        store.seedSelection(k, jobs)
        store.updateSelection(k, jobs, setOf(7))
        assertEquals(setOf(7), store.resolveSelection(k, jobs))

        // Different account/bot/session/turn/request never inherit prior selection.
        assertEquals(setOf(7, 23), store.resolveSelection(key(account = "acct-2"), jobs))
        assertEquals(setOf(7, 23), store.resolveSelection(key(profile = "bot-b"), jobs))
        assertEquals(setOf(7, 23), store.resolveSelection(key(sessionId = "sid-2"), jobs))
        assertEquals(setOf(7, 23), store.resolveSelection(key(turnId = "turn-2"), jobs))
        assertEquals(setOf(7, 23), store.resolveSelection(key(requestId = "req-2"), jobs))

        // Modified jobs list under same base identity fails closed to empty set.
        val alteredJobs = listOf(jobs[0], jobs[1].copy(summary = "different"))
        assertEquals(emptySet<Int>(), store.resolveSelection(key(jobList = alteredJobs), alteredJobs))

        // onRetired() and onUnused() clear all retained selections and flags.
        store.defaultUnchecked = true
        store.onRetired()
        assertFalse(store.defaultUnchecked)
        assertEquals(setOf(7, 23), store.resolveSelection(k, jobs))

        store.seedSelection(k, jobs)
        store.updateSelection(k, jobs, setOf(23))
        store.unrecoverable = true
        store.onUnused()
        assertFalse(store.unrecoverable)
        assertEquals(setOf(7, 23), store.resolveSelection(k, jobs))

        // Restored store (defaultUnchecked = true) seeds empty and allows manual re-check.
        val restored = ApprovalJobSelectionStore().apply { defaultUnchecked = true }
        assertTrue(restored.defaultUnchecked)
        assertEquals(emptySet<Int>(), restored.resolveSelection(k, jobs))
        restored.seedSelection(k, jobs)
        assertEquals(emptySet<Int>(), restored.resolveSelection(k, jobs))
        restored.updateSelection(k, jobs, setOf(7))
        assertEquals(setOf(7), restored.resolveSelection(k, jobs))

        // unrecoverable = true always fails closed even when selections exist.
        restored.unrecoverable = true
        assertEquals(emptySet<Int>(), restored.resolveSelection(k, jobs))
    }
}
