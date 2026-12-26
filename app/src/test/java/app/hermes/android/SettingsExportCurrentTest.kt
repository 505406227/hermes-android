package app.hermes.android

import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class SettingsExportCurrentTest {
    private class Destination(
        val afterWrite: () -> Unit = {},
    ) : ByteArrayOutputStream() {
        var closed = false

        override fun write(
            bytes: ByteArray,
            offset: Int,
            count: Int,
        ) {
            super.write(bytes, offset, count)
            afterWrite()
        }

        override fun close() {
            closed = true
            super.close()
        }
    }

    @Test
    fun pickerResultsSurviveRotationButNeverAuthorizeAnotherDirectionOrLogin() {
        val account = Any()
        val first = SettingsFileGrant("alpha", account, 0, 0L)
        val rotated = SettingsFileGrant("alpha", account, 0, 0L)
        assertEquals(first.read, rotated.read)
        assertEquals(first.write, rotated.write)
        assertFalse(first.read == rotated.write)
        assertTrue(first.mayReportTo(rotated))
        val changed =
            listOf(
                SettingsFileGrant("alpha", Any(), 0, 0L),
                SettingsFileGrant("alpha", account, 1, 0L),
                SettingsFileGrant("alpha", account, 0, 1L),
                SettingsFileGrant("beta", account, 0, 0L),
            )
        for (other in changed) {
            assertFalse(first.read == other.read)
            assertFalse(first.write == other.write)
            assertFalse(first.mayReportTo(other))
            assertFalse(exportProof(first.scope, "same") == exportProof(other.scope, "same"))
        }
    }

    @Test
    fun importChecksTheGrantBeforeOpeningAndBeforeReading() {
        val original = SettingsFileGrant("alpha", Any(), 0, 0L)
        var visible = original
        val checkCurrent = { check(original.read == visible.read) }
        val data = "private".encodeToByteArray()
        val source = ByteArrayInputStream(data)
        val late =
            runCatching {
                readReviewedSettings(checkCurrent) {
                    visible = SettingsFileGrant("alpha", Any(), 0, 0L)
                    source
                }
            }
        assertTrue(late.exceptionOrNull() is IllegalStateException)
        assertEquals(data.size, source.available())
        var opened = false
        val rejected =
            runCatching {
                readReviewedSettings(checkCurrent) {
                    opened = true
                    source
                }
            }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        assertFalse(opened)
        visible = original
        assertEquals("private", readReviewedSettings(checkCurrent) { source })
    }

    @Test
    fun changedProofOrRevocationDuringEncodingDoesNotOpenTheDestination() =
        runTest {
            var active = true
            val stale = writeReviewedSettings({ active }, { null }) { error("Unexpected open") }
            assertEquals(SettingsExportResult.Changed, stale)
            val revoked = writeReviewedSettings({ active }, { "private".also { active = false } }) { error("Unexpected open") }
            assertEquals(SettingsExportResult.Changed, revoked)
        }

    @Test
    fun accountOrDocumentChangeWhileOpeningClosesWithoutWriting() =
        runTest {
            for (changeAccount in listOf(true, false)) {
                var active = true
                var text = "private"
                val destination = Destination()
                val result =
                    writeReviewedSettings({ active }, { text }) {
                        if (changeAccount) active = false else text = "updated"
                        destination
                    }
                assertEquals(SettingsExportResult.Unconfirmed, result)
                assertTrue(destination.closed)
                assertEquals(0, destination.size())
            }
        }

    @Test
    fun revocationDuringSecondProofCheckStopsAtTheWriteBoundary() =
        runTest {
            var checks = 0
            var active = true
            val destination = Destination()
            val result =
                writeReviewedSettings(
                    current = { active },
                    confirmed = {
                        if (++checks == 2) active = false
                        "private"
                    },
                    open = { destination },
                )
            assertEquals(SettingsExportResult.Unconfirmed, result)
            assertEquals(2, checks)
            assertTrue(destination.closed)
            assertEquals(0, destination.size())
        }

    @Test
    fun cancellationWhileOpeningClosesWithoutWritingAndPropagates() =
        runTest {
            val destination = Destination()
            var returned = false
            val export =
                launch {
                    writeReviewedSettings({ true }, { "private" }) {
                        cancel()
                        destination
                    }
                    returned = true
                }
            export.join()
            assertTrue(export.isCancelled)
            assertFalse(returned)
            assertTrue(destination.closed)
            assertEquals(0, destination.size())
        }

    @Test
    fun revocationAfterFirstWriteStopsFurtherBytesAndWarnsAboutPartialFile() =
        runTest {
            var active = true
            val destination = Destination { active = false }
            val text = "p".repeat(DEFAULT_BUFFER_SIZE * 2)
            val result = writeReviewedSettings({ active }, { text }) { destination }
            assertEquals(SettingsExportResult.Unconfirmed, result)
            assertTrue(result.warning.orEmpty().contains("部分"))
            assertEquals(DEFAULT_BUFFER_SIZE, destination.size())
            assertTrue(destination.closed)
        }

    @Test
    fun exactUtf8RoundTripAndProviderFailureAreDistinct() =
        runTest {
            val text = "个人配置".repeat(DEFAULT_BUFFER_SIZE)
            val destination = Destination()
            assertEquals(SettingsExportResult.Saved, writeReviewedSettings({ true }, { text }) { destination })
            assertTrue(destination.closed)
            assertEquals(text, destination.toByteArray().decodeToString())
            val broken = Destination { throw IOException("write failed") }
            assertEquals(SettingsExportResult.Unconfirmed, writeReviewedSettings({ true }, { text }) { broken })
            assertTrue(broken.closed)
            assertEquals(SettingsExportResult.Unconfirmed, writeReviewedSettings({ true }, { text }) { null })
        }
}
