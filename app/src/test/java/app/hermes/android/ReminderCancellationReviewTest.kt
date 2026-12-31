package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class ReminderCancellationReviewTest {
    private val save: (() -> Unit) -> Boolean = { verify ->
        verify()
        true
    }

    @Test
    fun failureOrUnconfirmedWriteKeepsReviewVisible() {
        val unsaved: (() -> Unit) -> Boolean = { verify ->
            verify()
            false
        }
        assertFalse(retryReminderCancellation({ true }, { error("storage") }, { false }))
        assertFalse(retryReminderCancellation({ true }, unsaved, { false }))
        assertFalse(retryReminderCancellation({ true }, save, { true }))
        assertFalse(retryReminderCancellation({ true }, { true }, { false }))
        assertTrue(retryReminderCancellation({ true }, save, { false }))
    }

    @Test
    fun staleOrLockedOwnerCannotRetryOrReportSuccess() {
        var wrote = false
        var valid = true
        val retry: (() -> Unit) -> Boolean = { verify ->
            valid = false
            verify()
            wrote = true
            true
        }
        assertFalse(retryReminderCancellation({ valid }, retry, { false }))
        assertFalse(wrote)
        assertFalse(retryReminderCancellation({ false }, retry, { false }))
        assertFalse(wrote)
        valid = true
        val readBack = {
            valid = false
            false
        }
        assertFalse(retryReminderCancellation({ valid }, save, readBack))
    }

    @Test
    fun switchingAndUnrelatedFailuresNeverDiscardUnconfirmedCancellations() {
        val a = ReminderExitReview("a").apply { unconfirmed = true }
        val b = ReminderExitReview("b").apply { unconfirmed = true }
        val first = ReminderExitReviews().record(a, signedOut = true)
        assertSame(a, first.forOwner(null))
        assertSame(first, first.record(ReminderExitReview("b"), signedOut = true))
        assertNull(first.finish(a, null, true).forOwner("a"))
        val switched = first.endExitContext()
        assertNull(switched.forOwner(null))
        assertNull(switched.forOwner("c"))
        assertTrue(switched.hasOther("c"))
        assertSame(switched, switched.finish(a, "c", true))
        assertSame(switched, switched.finish(a, null, true))
        val both = switched.record(b, signedOut = false).record(ReminderExitReview("a"), signedOut = false)
        assertSame(a, both.forOwner("a"))
        assertSame(b, both.forOwner("b"))
        assertNull(both.forOwner(null))
        assertSame(both, both.finish(a, "a", false))
        val replacement = ReminderExitReview("a").apply { unconfirmed = true }
        val renewed = both.record(replacement, signedOut = true)
        assertSame(renewed, renewed.finish(a, "a", true))
        val remaining = renewed.finish(replacement, null, true)
        assertSame(b, remaining.forOwner("b"))
        assertNull(remaining.forOwner("a"))
        assertFalse(remaining.finish(b, "b", true).hasOther("c"))
    }

    @Test(expected = CancellationException::class)
    fun cancellationEscapes() {
        retryReminderCancellation({ true }, { throw CancellationException() }, { false })
    }
}
