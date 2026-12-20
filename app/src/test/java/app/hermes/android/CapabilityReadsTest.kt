package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CapabilityReadsTest {
    @Test fun sameOriginNetworkAndChatChangesInvalidateOnlyTheMatchingProfile() =
        runTest {
            val reads = CapabilityReads(this)
            val phone = RuntimeRoute(1L, 1, 2L)
            assertFalse(reads.changedRoute("a", phone))
            assertFalse(reads.changedRoute("b", phone))
            assertEquals(true, reads.changedRoute("a", phone.copy(network = 2)))
            assertFalse(reads.changedRoute("b", phone))
            assertEquals(true, reads.changedRoute("a", phone.copy(network = 2, chatConnection = 3L)))
            assertEquals(true, reads.changedRoute("b", phone.copy(grant = 2L)))
            reads.retain(setOf("b"))
            assertFalse(reads.changedRoute("a", phone))
        }

    @Test fun sharesPendingReadsAndTreatsAnEmptyResultAsFresh() = runTest {
        var time = 0L
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        val reads = CapabilityReads(this) { time }
        fun open(force: Boolean = false) {
            reads.read(
                "bot", CapabilityPart.Skills, force, allowed = { true },
                start = { it.copy(skillsLoading = true) },
                request = { calls++; gate.await() },
                accept = { prev, _ -> prev.copy(skillsLoading = false, skills = emptyList()) },
                fail = { _, _ -> error("unexpected failure") },
            )
        }
        open()
        runCurrent()
        open(force = true)
        gate.complete(Unit)
        runCurrent()
        open()
        time += 29_999
        open()
        runCurrent()
        assertEquals(1, calls)
        assertFalse(reads.values.getValue("bot").skillsLoading)
        time++
        open()
        runCurrent()
        open(force = true)
        runCurrent()
        assertEquals(3, calls)
    }

    @Test fun aWriteAndAnAccessChangeInvalidateAnOlderRead() = runTest {
        val reads = CapabilityReads(this)
        val late = CompletableDeferred<Unit>()
        var allowed = true
        fun read(id: String, replace: Boolean) {
            reads.read(
                "bot", CapabilityPart.Skills, force = true, replaced = replace, allowed = { allowed },
                start = { it },
                request = { current ->
                    if (!replace) late.await()
                    if (id == "old") assertFalse(current())
                    id
                },
                accept = { prev, value -> prev.copy(skillsError = value) },
                fail = { _, _ -> error("unexpected") },
            )
        }
        read("old", false)
        runCurrent()
        read("new", true)
        runCurrent()
        late.complete(Unit)
        runCurrent()
        assertEquals("new", reads.values.getValue("bot").skillsError)
        read("lost", true)
        allowed = false
        reads.retain(emptySet())
        runCurrent()
        assertNull(reads.values["bot"])
    }
}
