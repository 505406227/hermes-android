package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest

class VerifiedDeliveryTest {
    private val owner = "fixture-account:rose:private-session:receipt"
    private val payload = ByteArray(96_113) { (it % 251).toByte() }
    private var permitted = true
    private var current = owner
    private val pending = PendingDelivery(owner, payload, { permitted }, null)

    private class Destination : DeliveryDestination {
        val written = ByteArrayOutputStream()
        var opened = false
        var closed = false
        var aborts = 0
        var publishes = 0
        var afterWrite: () -> Unit = {}
        var afterClose: () -> Unit = {}
        var readBytes: (ByteArray) -> ByteArray = { it }
        var beforePublish: () -> Unit = {}
        var simulateShortWrites = false

        override fun open(verify: () -> Unit) {
            verify()
            check(!opened)
            opened = true
        }

        override fun write(
            block: ByteArray,
            from: Int,
            length: Int,
        ): Int {
            check(opened && !closed && length in 1..32768)
            val count = if (simulateShortWrites) minOf(317, length) else length
            written.write(block, from, count)
            afterWrite()
            return count
        }

        override fun closeForRead() {
            closed = true
            afterClose()
        }

        override fun read(): InputStream {
            check(closed)
            return ByteArrayInputStream(readBytes(written.toByteArray()))
        }

        override fun publish(verify: () -> Unit): String {
            check(closed)
            beforePublish()
            verify()
            publishes++
            return "ok"
        }

        override fun abort(
            length: Long,
            digest: ByteArray,
        ) {
            assertEquals(written.size().toLong(), length)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(written.toByteArray()), digest)
            aborts++
        }
    }

    @Test
    fun shortWritesAreReassembledAndReadBackAfterClose() =
        runBlocking {
            val destination = Destination().apply { simulateShortWrites = true }
            assertEquals("ok", pending.saveVerified({ current }, destination))
            assertArrayEquals(payload, destination.written.toByteArray())
            assertEquals(1, destination.publishes)
            assertEquals(0, destination.aborts)
        }

    @Test
    fun truncationExtraByteEqualLengthCorruptionAndCloseFailureCannotPublish() =
        runBlocking {
            val failures: List<Destination.() -> Unit> =
                listOf(
                    { readBytes = { it.copyOf(it.size - 1) } },
                    { readBytes = { it + 3.toByte() } },
                    { readBytes = { it.apply { this[lastIndex]++ } } },
                    { afterClose = { throw IllegalStateException("device full") } },
                    { afterClose = { permitted = false } },
                    {
                        readBytes = {
                            current = "other"
                            it
                        }
                    },
                    { beforePublish = { permitted = false } },
                )
            for (fail in failures) {
                current = owner
                permitted = true
                val destination = Destination().apply(fail)
                assertTrue(runCatching { pending.saveVerified({ current }, destination) }.isFailure)
                assertEquals(0, destination.publishes)
                assertEquals(1, destination.aborts)
            }
        }

    @Test
    fun revokedGrantCannotWriteAnotherPartialBlockAndStaleOwnerCannotOpen() =
        runBlocking {
            val destination =
                Destination().apply {
                    simulateShortWrites = true
                    afterWrite = { permitted = false }
                }
            assertTrue(runCatching { pending.saveVerified({ current }, destination) }.isFailure)
            assertEquals(317, destination.written.size())
            assertEquals(1, destination.aborts)
            assertEquals(0, destination.publishes)
            permitted = true
            val fresh = Destination()
            assertTrue(runCatching { pending.saveVerified({ "other" }, fresh) }.isFailure)
            assertFalse(fresh.opened)
            assertEquals(0, fresh.aborts)
        }

    @Test
    fun cancelledVerificationAbortsAnUnpublishedRowAndPropagatesCancellation() =
        runBlocking {
            val destination = Destination()
            var publishedCalled = false
            val failure =
                runCatching {
                    pending.saveVerified(
                        currentOwner = { current },
                        destination = destination,
                        onPublished = { publishedCalled = true },
                    ) { throw CancellationException("stop") }
                }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(failure is DeliveryPublishedCancellationException)
            assertFalse(publishedCalled)
            assertEquals(1, destination.aborts)
            assertEquals(0, destination.publishes)
        }

    @Test
    fun postPublishCancellationReportsPublishedInsteadOfAborting() =
        runBlocking {
            val destination = Destination()
            var publishedNotice: String? = null
            var cancelAfterPublish = false
            val wrapped =
                object : DeliveryDestination by destination {
                    override fun publish(verify: () -> Unit): String {
                        val result = destination.publish(verify)
                        cancelAfterPublish = true
                        return result
                    }
                }
            val failure =
                runCatching {
                    pending.saveVerified(
                        currentOwner = {
                            if (cancelAfterPublish) throw CancellationException("post-publish cancel")
                            current
                        },
                        destination = wrapped,
                        onPublished = { publishedNotice = it },
                    )
                }.exceptionOrNull()
            assertTrue(failure is DeliveryPublishedCancellationException)
            assertEquals("ok", (failure as DeliveryPublishedCancellationException).publishedMessage)
            assertEquals("ok", publishedNotice)
            assertEquals(1, destination.publishes)
            assertEquals(0, destination.aborts)
        }

    @Test
    fun postPublishVerificationFailureReportsUnverifiedWithoutAborting() =
        runBlocking {
            val destination = Destination()
            var publishedNotice: String? = null
            var failAfterPublish = false
            val wrapped =
                object : DeliveryDestination by destination {
                    override fun publish(verify: () -> Unit): String {
                        val result = destination.publish(verify)
                        failAfterPublish = true
                        return result
                    }
                }
            val failure =
                runCatching {
                    pending.saveVerified(
                        currentOwner = {
                            if (failAfterPublish) throw IllegalStateException("post-publish verify failed")
                            current
                        },
                        destination = wrapped,
                        onPublished = { publishedNotice = it },
                    )
                }.exceptionOrNull()
            assertTrue(failure is DeliveryPublishedUnverifiedException)
            assertEquals("ok", (failure as DeliveryPublishedUnverifiedException).publishedMessage)
            assertEquals("ok", publishedNotice)
            assertEquals(1, destination.publishes)
            assertEquals(0, destination.aborts)
        }

    @Test
    fun rebootAndAnOldAcknowledgementCannotReplayOrDismissANewInterruption() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val selected = DocumentSaveJournal(prefs, owner)
        val first = selected.begin()
        assertFalse(prefs.all.toString().contains("rose"))
        assertNull(selected.pending())
        assertFalse(selected.acknowledge(first))
        assertTrue(runCatching { DocumentSaveJournal(prefs, owner).begin() }.isFailure)
        assertTrue(selected.finish(first, false))
        val restored = DocumentSaveJournal(prefs, owner)
        assertEquals(first, restored.pending())
        assertNull(DocumentSaveJournal(prefs, "other").pending())
        assertTrue(restored.acknowledge(first))
        restored.interruptedPicker()
        assertFalse(selected.acknowledge(first))
        val second = requireNotNull(restored.pending())
        assertTrue(restored.acknowledge(second))
        val third = restored.begin()
        assertFalse(selected.finish(first, true))
        assertTrue(restored.finish(third, true))
        assertNull(restored.pending())
    }

    @Test
    fun saveJournalFailsClosedAndRestoresTheUnresolvedRecordOnDiskFailure() {
        var durable = false
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { durable }
        val journal = DocumentSaveJournal(prefs, owner)
        assertTrue(runCatching { journal.begin() }.isFailure)
        assertTrue(prefs.all.isEmpty())
        durable = true
        val first = journal.begin()
        durable = false
        assertFalse(journal.finish(first, true))
        assertEquals(first, journal.pending())
        assertFalse(journal.acknowledge(first))
        durable = true
        assertTrue(journal.acknowledge(first))
    }

    @Test
    fun pendingCleanupRequiresTheSameOwnedUnpublishedDownloadOnTheOriginalVolume() {
        val item = PendingDownloadRow(22, 13, "fixture", "test.txt", "Download/Hermes/", true, "primary-v1")
        val fingerprint = item.fingerprint()
        assertTrue(item.matches(fingerprint, item.owner, item.folder))
        assertFalse(fingerprint.contains(item.name))
        for (other in listOf(
            item.copy(pending = false),
            item.copy(generation = 14),
            item.copy(owner = "other"),
            item.copy(folder = "Download/"),
            item.copy(id = 23),
            item.copy(volume = "primary-v2"),
            item.copy(name = "new.txt"),
        )) {
            assertFalse(other.matches(fingerprint, item.owner, item.folder))
        }
    }

    @Test
    fun savePickedWithJournalClearsOnPreOpenRejectionAndKeepsPartialAfterDescriptorOpen() =
        runBlocking {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val journal = DocumentSaveJournal(prefs, owner)

            var preOpenRejected = false
            var started = false
            val preOpenErr =
                runCatching {
                    savePickedWithJournal(
                        journal = journal,
                        openedWritableDescriptor = { false },
                        onStarted = { started = true },
                        onPreOpenRejected = { preOpenRejected = true },
                    ) {
                        throw ApiException("请选择一个新的空文件，或使用保存到下载")
                    }
                }.exceptionOrNull()
            assertTrue(started)
            assertTrue(preOpenRejected)
            assertTrue(preOpenErr is ApiException)
            assertNull("Pre-open rejection must not leave journal PARTIAL", journal.pending())

            var postOpenRejected = false
            val postOpenErr =
                runCatching {
                    savePickedWithJournal(
                        journal = journal,
                        openedWritableDescriptor = { true },
                        onPreOpenRejected = { postOpenRejected = true },
                    ) {
                        throw ApiException("写入中断")
                    }
                }.exceptionOrNull()
            assertFalse(postOpenRejected)
            assertTrue(postOpenErr is ApiException)
            assertTrue("Post-open failure must leave journal PARTIAL", journal.pending() != null)
            assertTrue(journal.acknowledge(requireNotNull(journal.pending())))

            var durable = true
            val failingPrefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { durable }
            val failingJournal = DocumentSaveJournal(failingPrefs, owner)
            var preOpenOnDiskFail = false
            val diskFailErr =
                runCatching {
                    savePickedWithJournal(
                        journal = failingJournal,
                        openedWritableDescriptor = { false },
                        onPreOpenRejected = { preOpenOnDiskFail = true },
                    ) {
                        durable = false
                        throw ApiException("请选择一个新的空文件，或使用保存到下载")
                    }
                }.exceptionOrNull()
            assertFalse(preOpenOnDiskFail)
            assertTrue(diskFailErr?.message.orEmpty().contains("上次另存未能确认"))
            assertTrue(failingJournal.pending() != null)
        }
}
