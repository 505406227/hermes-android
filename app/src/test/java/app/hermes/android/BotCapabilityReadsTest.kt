package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BotCapabilityReadsTest {
    private val server = PhoneServer("notes", "example.invalid", true)

    @Test
    fun localSkillOwnershipRequiresTheImportedEntryAndStableKeysFollowRows() {
        val local = ImportedSkill("notes", "work", "body")
        val actions = PhoneSkillActions(listOf(local), {}, {}, {}, loading = false, failed = false)
        val imported = local.directoryItem
        val other = imported.copy(category = "other")
        assertEquals(local, actions.ownerOf(imported))
        assertNull(actions.ownerOf(other))
        assertNull(actions.ownerOf(imported.copy(description = "elsewhere")))
        val before = skillRowKeys(listOf(imported, other, other))
        val after = skillRowKeys(listOf(SkillCapabilityItem("new"), imported, other, other))
        assertEquals(3, before.distinct().size)
        assertEquals(before, after.drop(1))
    }

    @Test
    fun tabChangesAndOverlappingPullsJoinOneReadAndToolsExpireOnExplicitRefresh() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var reads = 0
        var tools = 0
        val rows = PhoneMcpDirectory({ true }) {
            reads++
            started.complete(Unit)
            resume.await()
            listOf(server)
        }
        val open = async { rows.refresh() }
        started.await()
        assertTrue(rows.loading)
        rows.refresh(force = true)
        resume.complete(Unit)
        open.await()
        repeat(3) {
            rows.refresh()
            assertEquals(listOf("lookup"), rows.serverTools(server) { tools++; listOf("lookup") })
        }
        assertEquals(1, reads)
        assertEquals(1, tools)
        rows.refresh(force = true)
        rows.serverTools(server) { tools++; listOf("lookup") }
        assertEquals(2, reads)
        assertEquals(2, tools)
    }

    @Test
    fun failureIsNotAnEmptyDirectoryAndLossOfAccessDropsPreviouslyVisibleRows() = runTest {
        var allowed = true
        var result: List<PhoneServer>? = null
        val rows = PhoneMcpDirectory({ allowed }) { result ?: error("offline") }
        rows.refresh()
        assertTrue(rows.failed)
        assertNull(rows.rows)
        result = emptyList()
        rows.refresh()
        assertFalse(rows.failed)
        assertEquals(emptyList<PhoneServer>(), rows.rows)
        result = listOf(server)
        rows.refresh(force = true)
        result = null
        rows.refresh(force = true)
        assertTrue(rows.failed)
        assertEquals(listOf(server), rows.rows)
        allowed = false
        rows.refresh()
        assertNull(rows.rows)
        assertNull(rows.serverTools(server) { error("unauthorized") })
    }

    @Test
    fun cachedPhoneDirectoryExpiresAndDeniedAccessClearsItImmediately() = runTest {
        var clock = 0L
        var reads = 0
        val rows = PhoneMcpDirectory({ true }, { clock }) {
            reads++
            if (reads == 2) throw ApiException("denied", 403)
            listOf(server)
        }
        rows.refresh()
        clock = 29_999L
        rows.refresh()
        assertEquals(1, reads)
        clock = 30_000L
        rows.refresh()
        assertEquals(2, reads)
        assertNull(rows.rows)
        assertTrue(rows.failed)
        assertFalse(rows.loading)
    }

    @Test
    fun uncertainChangesCannotBeSentAgainUntilTheLatestStateIsKnown() = runTest {
        var available = true
        var changes = 0
        val rows = PhoneMcpDirectory({ true }) { if (available) listOf(server) else error("offline") }
        rows.refresh()
        val removed = rows.change({ it - server }) {
            changes++
            assertEquals(emptyList<PhoneServer>(), rows.rows)
            available = false
            error("response lost")
        }
        assertFalse(removed)
        assertTrue(rows.needsCheck)
        assertEquals(listOf(server), rows.rows)
        assertFalse(rows.change({ it - server }) { changes++ })
        assertEquals(1, changes)
        available = true
        rows.refresh(force = true)
        assertFalse(rows.needsCheck)
    }

    @Test
    fun olderToolProbeCannotClearANewerAuthorizedRead() = runTest {
        val directory = PhoneMcpDirectory({ true }) { listOf(server) }
        directory.refresh()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val stale = async {
            runCatching {
                directory.serverTools(server) {
                    started.complete(Unit)
                    resume.await()
                    throw ApiException("stale denial", 403)
                }
            }
        }
        started.await()
        directory.refresh(force = true)
        resume.complete(Unit)
        assertTrue(stale.await().isFailure)
        assertEquals(listOf(server), directory.rows)
        assertFalse(directory.failed)
    }

    @Test
    fun lateReadCannotUndoAnAcknowledgedToggle() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var read = 0
        val changed = server.copy(enabled = false)
        val rows = PhoneMcpDirectory({ true }) {
            when (++read) {
                1 -> listOf(server)
                2 -> {
                    started.complete(Unit)
                    resume.await()
                    listOf(server)
                }
                else -> listOf(changed)
            }
        }
        rows.refresh()
        val old = async { rows.refresh(force = true) }
        started.await()
        assertTrue(rows.change({ listOf(changed) }) { assertEquals(listOf(changed), rows.rows) })
        resume.complete(Unit)
        old.await()
        assertEquals(listOf(changed), rows.rows)
        assertFalse(rows.needsCheck)
        assertFalse(rows.loading)
    }
}
