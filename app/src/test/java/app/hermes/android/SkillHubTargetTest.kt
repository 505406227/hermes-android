package app.hermes.android

import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillHubTargetTest {
    private val entry = SkillHubEntry("Demo", "local", "official", "catalog/demo", "trusted")

    @Test
    fun anAbsentGrantCannotAuthorizeAnUnverifiedProfileOrBecomeValidLater() =
        runTest {
            val store =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> error("No profile request") },
                    loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            try {
                val before = store.avatarGrant("alpha")
                assertNull(before)
                val captured = skillHubTarget(store, "alpha", before) { true }
                assertFalse(captured())
                store.refreshDirectory()
                assertFalse(captured())
                assertTrue(skillHubTarget(store, "alpha", store.avatarGrant("alpha")) { true }.invoke())
            } finally {
                store.close()
            }
        }

    @Test
    fun removingAndRegrantingTheSameNameCannotReviveThePreviousOpening() =
        runTest {
            var names = listOf("beta", "alpha")
            val store =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> error("No profile request") },
                    loadDirectory = { NativeProfileDirectory(names.first(), names) },
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            try {
                store.refreshDirectory()
                val original = requireNotNull(store.avatarGrant("alpha"))
                val captured = skillHubTarget(store, "alpha", original) { true }
                val other = skillHubTarget(store, "beta", store.avatarGrant("beta")) { true }
                assertTrue(captured())
                names = listOf("beta")
                store.refreshDirectory()
                assertFalse(captured())
                assertTrue(other())
                names = listOf("beta", "alpha")
                store.refreshDirectory()
                val current = requireNotNull(store.avatarGrant("alpha"))
                assertNotEquals(original, current)
                assertFalse(captured())
                assertTrue(other())
                assertTrue(skillHubTarget(store, "alpha", current) { true }.invoke())
            } finally {
                store.close()
            }
        }

    @Test
    fun aClosingPageCannotPublishToTheNextOpeningEvenForTheSameBot() {
        val owner = TaskOwner("https://test.invalid", "synthetic", 1, 1, "alpha", 2L, 1L to 1L)
        val navigation = MobileNavigation(HomePage.Chat)
        val first = NavigationOverlay.Page(ParityRoute.Plugins, owner)
        navigation.overlay = first
        val gate = SkillHubMutationGate(skillHubTarget(null, "alpha", null) { navigation.overlay === first })
        gate.entries = listOf(entry)
        assertTrue(gate.canStart(entry))
        gate.busyId = entry.identifier
        assertTrue(gate.ownsRequest(entry))
        navigation.overlay = null
        assertFalse(gate.ownsRequest(entry))
        val second = NavigationOverlay.Page(ParityRoute.Plugins, owner)
        navigation.overlay = second
        assertFalse(gate.ownsRequest(entry))
        gate.busyId = null
        assertFalse(gate.canStart(entry))
        val current = SkillHubMutationGate { navigation.overlay === second }
        current.entries = listOf(entry)
        assertTrue(current.canStart(entry))
    }

    @Test
    fun cancellingDetailsReleasesReadsButCannotReleaseAReplacementOrAMutation() {
        val gate = SkillHubMutationGate { true }
        gate.entries = listOf(entry)
        val initial = Job()
        gate.detailJob = initial
        assertTrue(gate.busy)
        assertTrue(gate.ownsDetail(initial, entry))
        assertFalse(gate.canStart(entry))
        gate.cancelReads()
        assertTrue(initial.isCancelled)
        assertFalse(gate.busy)
        val replacement = entry.copy()
        gate.entries = listOf(replacement)
        val next = Job()
        gate.detailJob = next
        try {
            gate.finishDetail(initial)
            assertTrue(gate.ownsDetail(next, replacement))
            assertFalse(gate.ownsDetail(next, entry))
            assertFalse(gate.ownsDetail(initial, replacement))
            assertFalse(gate.canStart(replacement))
            gate.finishDetail(next)
            gate.busyId = replacement.identifier
            gate.cancelReads()
            assertTrue(gate.ownsRequest(replacement))
            assertFalse(gate.canStart(replacement))
        } finally {
            next.cancel()
        }
    }

    @Test
    fun retiringIsPermanentAndDropsOutstandingReads() {
        val gate = SkillHubMutationGate { true }
        val search = Job()
        gate.entries = listOf(entry)
        gate.searchJob = search
        gate.retire()
        assertTrue(search.isCancelled)
        assertNull(gate.searchJob)
        assertTrue(gate.entries.isEmpty())
        assertFalse(gate.current)
        gate.entries = listOf(entry)
        assertFalse(gate.canStart(entry))
    }

    @Test
    fun staleOrReplacedResultsCannotPublishLateMutations() {
        var current = true
        val gate = SkillHubMutationGate { current }
        gate.entries = listOf(entry)
        assertFalse(gate.ownsRequest(entry))
        gate.busyId = entry.identifier
        assertTrue(gate.ownsRequest(entry))
        val replacement = entry.copy()
        gate.entries = listOf(replacement)
        assertFalse(gate.ownsRequest(entry))
        gate.entries = emptyList()
        assertFalse(gate.ownsRequest(replacement))
        gate.entries = listOf(entry)
        current = false
        assertFalse(gate.ownsRequest(entry))
        current = true
        gate.active = false
        assertFalse(gate.ownsRequest(entry))
    }
}
