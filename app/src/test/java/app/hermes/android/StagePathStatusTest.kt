package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Arrays

class StagePathStatusTest {
    private val original = StageVersion(12, 250, 1_048_576, 99, 10, 99, 10)
    private val published = original.copy(nanos = 15)
    private val moved = published.copy(nanos = 20)
    private val other = moved.copy(inode = 251)

    @Test
    fun theNameMustStillIdentifyTheHeldFileAfterOpeningOrScanningIt() {
        val bytes = ByteArray(original.size.toInt()) { (it % 239).toByte() }
        val stored = bytes.copyOf()
        for (moveDuringScan in listOf(false, true)) {
            for (replacement in listOf(null, other)) {
                var held = if (moveDuringScan) published else moved
                var name = if (moveDuringScan) published else replacement
                var scans = 0
                val checked =
                    original.verifyReader(bytes.size, bytes, { held }) { expected, offset, count ->
                        if (moveDuringScan && scans == 1) {
                            held = moved
                            name = replacement
                        }
                        scans++
                        Arrays.equals(expected, offset, offset + count, stored, offset, offset + count)
                    }
                // Both already opened descriptors and every byte still match the moved inode.
                assertEquals(moved, checked)
                assertEquals(if (moveDuringScan) 4 else 2, scans)
                val status = requireNotNull(checked).pathStatus({ name }, { held }) {}
                assertEquals(StagePathStatus.Lost, status)
            }
        }
    }

    @Test
    fun aLateMetadataUpdateOnlyAllowsAnotherProofAndCannotAuthorizeTheMutation() {
        assertEquals(StagePathStatus.Current, original.pathStatus({ original }, { original }) {})
        assertEquals(StagePathStatus.Recheck, original.pathStatus({ published }, { published }) {})
        assertEquals(StagePathStatus.Recheck, original.pathStatus({ original }, { published }) {})
        assertFalse(original.readyToMove({ true }, { published }, { published }) {})
        val lost =
            listOf(
                null,
                other,
                original.copy(device = 42),
                original.copy(modifiedNanos = 11),
                original.copy(size = 0),
                original.copy(nanos = 1),
            )
        for (candidate in lost) {
            assertEquals(StagePathStatus.Lost, original.pathStatus({ candidate }, { original }) {})
            assertEquals(StagePathStatus.Lost, original.pathStatus({ original }, { candidate }) {})
        }
    }

    @Test
    fun movingDuringTheFinalAuthorizationCheckInvalidatesTheHeldVersion() {
        var name = original
        var pinned = original
        var checks = 0
        val status =
            original.pathStatus({ name }, { pinned }) {
                checks++
                if (checks == 2) {
                    name = other
                    pinned = moved
                }
            }
        assertEquals(StagePathStatus.Recheck, status)
        assertEquals(StagePathStatus.Lost, moved.pathStatus({ name }, { pinned }) {})
    }

    @Test
    fun cleanupRejectsAReusedNameEvenWhenAllPreviouslyOpenedBytesMatch() {
        val partial = moved.copy(size = 32_768)
        val old = ByteArray(32_768) { 7 }
        assertTrue(partial.ownsPrefix(partial, old.size, old, old.copyOf()))
        var name = partial
        assertEquals(StagePathStatus.Current, partial.pathStatus({ name }, { partial }) {})
        name = partial.copy(inode = 999)
        assertEquals(StagePathStatus.Lost, partial.pathStatus({ name }, { partial }) {})
    }

    @Test
    fun aChangedSourceOrOccupiedDestinationStopsBackupInstallationAndRecovery() {
        assertTrue(original.readyToMove({ true }, { original }, { original }) {})
        assertFalse(original.readyToMove({ false }, { original }, { original }) {})
        for (replacement in listOf(null, other, original.copy(modifiedNanos = 100), published)) {
            var name: StageVersion? = original
            val ready =
                original.readyToMove(
                    directoryMatches = {
                        name = replacement
                        true
                    },
                    atPath = { name },
                    held = { original },
                    guard = {},
                )
            assertFalse(ready)
        }
        var occupied = false
        val ready =
            original.readyToMove(
                directoryMatches = { !occupied },
                atPath = {
                    occupied = true
                    original
                },
                held = { original },
                guard = {},
            )
        assertFalse(ready)
    }

    @Test
    fun losingTheGrantDuringAnyLookupImmediatelyEndsTheOperation() {
        val revoked = SecurityException()
        for (cut in 1..4) {
            var guards = 0
            var reads = 0
            val failure =
                runCatching {
                    original.readyToMove(
                        directoryMatches = { true },
                        atPath = {
                            reads++
                            original
                        },
                        held = { original },
                        guard = {
                            guards++
                            if (guards == cut) throw revoked
                        },
                    )
                }.exceptionOrNull()
            assertSame(revoked, failure)
            assertEquals(cut, guards)
            assertEquals(cut / 2, reads)
        }
    }

    @Test
    fun anEmptySystemDocumentMustReachStableEofWithoutAnyIdentityOrWriteTimeChange() {
        val empty = original.copy(size = 0)
        val settled = published.copy(size = 0)
        assertEquals(empty, empty.verifyEmpty({ empty }) { true })
        assertEquals(settled, empty.verifyEmpty({ settled }) { true })
        val states = listOf(empty, settled, settled, settled).iterator()
        assertEquals(settled, empty.verifyEmpty({ states.next() }) { true })
        for (version in listOf(null, other.copy(size = 0), published, settled.copy(modifiedNanos = 11))) {
            assertNull(empty.verifyEmpty({ version }) { true })
        }
        assertNull(empty.verifyEmpty({ settled }) { false })
        var timestamp = 12L
        assertNull(empty.verifyEmpty({ empty.copy(nanos = timestamp++) }) { true })
        assertEquals(StagePathStatus.Lost, settled.pathStatus({ other.copy(size = 0) }, { settled }) {})
    }
}
