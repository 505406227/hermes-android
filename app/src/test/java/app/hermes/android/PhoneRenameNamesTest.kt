package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Arrays

class PhoneRenameNamesTest {
    private val source = StageVersion(24, 36, 368_000, 10, 2, 10, 2)
    private val published = source.copy(nanos = 8_000_002)

    private fun names() = PhoneRenameNames("opaque-id", "temp", "sample.txt")

    @Test
    fun aSingleUnambiguousSourceAndAnEmptyDestinationAreRequired() {
        val valid = names()
        valid.observe("other", "sibling")
        assertFalse(valid.canRename)
        valid.observe("opaque-id", "temp")
        assertTrue(valid.canRename)
        for (row in listOf("opaque-id" to "temp", "new" to "temp", "opaque-id" to "moved", null to "x", "x" to null)) {
            val listing = names()
            listing.observe("opaque-id", "temp")
            listing.observe(row.first, row.second)
            assertFalse(listing.canRename)
        }
        for (name in listOf("sample.txt", "Sample.txt")) {
            val listing = names()
            listing.observe("user", name)
            listing.observe("opaque-id", "temp")
            assertFalse(listing.canRename)
            assertTrue(listing.occupied)
        }
        for (name in listOf("TEMP", "path/part", "..", " ")) {
            val listing = names()
            listing.observe("opaque-id", "temp")
            listing.observe("user", name)
            assertFalse(listing.canRename)
        }
    }

    @Test
    fun targetCreatedAtEitherSideOfTheLastSourceOpenIsNotInstalledOver() {
        for (cut in listOf(3, 4, 0)) {
            var occupied = false
            var guards = 0
            var opens = 0
            var listings = 0
            val ready =
                source.readyToMove(
                    directoryMatches = { !occupied },
                    atPath = {
                        assertEquals(0, listings)
                        opens++
                        source
                    },
                    held = { source },
                    finalNames = {
                        listings++
                        val listing = names()
                        listing.observe("opaque-id", "temp")
                        if (occupied) listing.observe("user", "sample.txt")
                        listing.canRename
                    },
                    guard = {
                        guards++
                        if (guards == cut) occupied = true
                    },
                )
            assertEquals(cut == 0, ready)
            assertEquals(2, opens)
            assertEquals(1, listings)
            assertEquals(if (cut == 0) 5 else 4, guards)
        }
    }

    @Test
    fun authorityAndSourceMustStillMatchAfterTheLastNamesQuery() {
        var pinned = source
        val ready =
            source.readyToMove(
                directoryMatches = { true },
                atPath = { source },
                held = { pinned },
                finalNames = {
                    pinned = published
                    true
                },
                guard = {},
            )
        assertFalse(ready)
        val revoked = SecurityException()
        var queries = 0
        val failure =
            runCatching {
                source.readyToMove(
                    directoryMatches = { true },
                    atPath = { source },
                    held = { source },
                    finalNames = { ++queries == 1 },
                    guard = { if (queries > 0) throw revoked },
                )
            }.exceptionOrNull()
        assertSame(revoked, failure)
        assertEquals(1, queries)
    }

    @Test
    fun anInterruptedLastBlockNeedsEveryByteAndAStableFreshBindingBeforeCleanup() {
        val bytes = ByteArray(source.size.toInt()) { it.toByte() }
        val stored = bytes.copyOf()
        for (modified in listOf(false, true)) {
            if (modified) stored[stored.lastIndex]++
            var scanned = 0
            val result =
                source.cleanupProof({ published }, { published }) {
                    source.verifyReader(bytes.size, bytes, { published }) { data, offset, count ->
                        scanned += count
                        Arrays.equals(data, offset, offset + count, stored, offset, offset + count)
                    }
                }
            assertEquals(bytes.size, scanned)
            assertEquals(if (modified) null else published, result)
        }
    }

    @Test
    fun cleanupDoesNotFollowAMoveOrRetryUnsettledVersions() {
        assertEquals(source, source.cleanupProof({ source }, { source }) { error("unexpected scan") })
        val changed = listOf(null, published.copy(inode = 37), published.copy(modifiedNanos = 3))
        for (replacement in changed) {
            assertNull(source.cleanupProof({ replacement }, { source }) { error("must not open a different file") })
        }
        for (replacement in changed + published.copy(nanos = 9_000_000)) {
            var current: StageVersion? = published
            var scans = 0
            val result =
                source.cleanupProof({ current }, { published }) {
                    scans++
                    current = replacement
                    published
                }
            assertNull(result)
            assertEquals(1, scans)
        }
    }

    @Test
    fun aLateConflictKeepsTheExistingOwnerScopedReminderOrCreatesOneForAnUnconfirmedName() {
        for (existing in listOf("id", "stage:id", null)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val records = PhoneBackupRecords(prefs)
            records.begin("owner", "stage:id")
            if (existing == "id") {
                records.begin("owner", existing)
                records.finish(existing, false)
            }
            val issue = if (existing == null) PhoneNameIssue.Unconfirmed else PhoneNameIssue.Occupied
            val installation = PhoneRenameAttempt()
            if (existing == null) installation.dispatch { Unit }
            records.finishStage("owner", "id", existing != "stage:id", installation, issue)
            val cold = PhoneBackupRecords(prefs)
            val key = existing ?: "rename:id"
            assertNull(cold.unresolved("other"))
            assertEquals(key, cold.unresolved("owner"))
            assertEquals(issue, cold.pending("owner")?.issue)
            assertFalse(prefs.all.values.any { it == "owner" })
            cold.dismiss("owner", checkNotNull(cold.pending("owner")))
            assertTrue(prefs.all.isEmpty())
        }
    }
}
