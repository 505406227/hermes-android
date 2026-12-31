package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupDownloadTest {
    private fun zip(): ByteArray =
        ByteArrayOutputStream()
            .also { bytes ->
                ZipOutputStream(bytes).use {
                    it.putNextEntry(ZipEntry("backup.txt"))
                    it.write("test".encodeToByteArray())
                    it.closeEntry()
                }
            }.toByteArray()

    @Test
    fun pickerCannotTransferAReceiptToAnotherInstanceProfileOrBackup() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val receipt = SpawnedActionReceipt(true, 7, "backup", "first", "one.zip")
                val ready = BackgroundActionStatus("backup", false, 0, 7, "first", emptyList())
                val selection = PendingBackupDownload(api, "rose", receipt)
                selection.verify(api, "rose", receipt, ready)
                withDashboardTestApi { otherServer, other ->
                    val client = SystemOpsClient(other.origin, other.authenticatedHttpClient, services = other.services)
                    val document = BackupDocument({}) { error("must not open") }
                    val failure =
                        runCatching {
                            document.use {
                                client.downloadBackup(selection.archive, it, "rose") { selection.verify(other, "rose", receipt, ready) }
                            }
                        }.exceptionOrNull()
                    assertTrue(failure is ApiException)
                    assertEquals(0, otherServer.requestCount)
                }
                assertTrue(runCatching { selection.verify(api, "jade", receipt, ready) }.isFailure)
                assertTrue(runCatching { selection.verify(api, "rose", receipt.copy(actionId = "next"), ready) }.isFailure)
                assertTrue(runCatching { selection.verify(api, "rose", receipt, ready.copy(running = true)) }.isFailure)
                api.services.restrictProfiles(setOf("jade"))
                assertTrue(runCatching { selection.verify(api, "rose", receipt, ready) }.isFailure)
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun oldPickerCannotFollowTheSameBotAfterAccessReturns() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val receipt = SpawnedActionReceipt(true, 7, "backup", archive = "one.zip")
                val ready = BackgroundActionStatus("backup", false, 0, 7, null, emptyList())
                val selection = PendingBackupDownload(api, "rose", receipt)
                selection.verify(api, "rose", receipt, ready)
                for (profile in listOf("jade", "rose")) {
                    server.enqueue(MockResponse().setBody("""{"profiles":[{"name":"$profile"}]}"""))
                    server.enqueue(MockResponse().setBody("""{"current":"$profile","active":"$profile"}"""))
                    api.nativeGateway.profileDirectory()
                }
                assertTrue(runCatching { selection.verify(api, "rose", receipt, ready) }.isFailure)
                PendingBackupDownload(api, "rose", receipt).verify(api, "rose", receipt, ready)
                assertEquals(4, server.requestCount)
            }
        }

    @Test
    fun backupStatusMustBelongToTheSpawnedActionEvenIfTheServerIgnoresTheQueryId() {
        val receipt = SpawnedActionReceipt(true, 7, "backup", "one", "one.zip")
        val ready = BackgroundActionStatus("backup", false, 0, 7, null, emptyList())
        assertTrue(ready.matchesBackupReceipt(receipt.copy(actionId = null)))
        assertTrue(ready.matchesBackupReceipt(receipt))
        assertTrue(ready.copy(pid = null, actionId = "one").matchesBackupReceipt(receipt.copy(pid = null)))
        assertFalse(ready.copy(name = "import").matchesBackupReceipt(receipt))
        assertFalse(ready.copy(pid = null).matchesBackupReceipt(receipt))
        assertFalse(ready.copy(pid = 8, actionId = "one").matchesBackupReceipt(receipt))
        assertFalse(ready.copy(actionId = "two").matchesBackupReceipt(receipt))
    }

    @Test
    fun refusalAndExplicitWaitBeforePickerOrAfterSelectionLeaveTheDocumentUnopened() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = SystemOpsClient(api.origin, api.authenticatedHttpClient, services = api.services)
                for (code in listOf(403, 429, 503)) {
                    val profile = "user$code"
                    client.requireBackupDownload(profile)
                    server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "120"))

                    suspend fun attempt(): Throwable {
                        val doc = BackupDocument({}) { error("must not open") }
                        val failure =
                            runCatching { doc.use { client.downloadBackup("one.zip", it, profile) } }.exceptionOrNull()
                        assertTrue(doc.failureMessage(requireNotNull(failure)).contains(BACKUP_UNWRITTEN))
                        return failure
                    }
                    assertEquals(code, (attempt() as ApiException).httpCode)
                    if (code != 403) {
                        val blocked = runCatching { client.requireBackupDownload(profile) }.exceptionOrNull()
                        assertTrue(blocked is ServiceReadDeferred)
                        assertTrue(attempt() is ServiceReadDeferred)
                    }
                }
                assertEquals(3, server.requestCount)
                client.requireBackupDownload("independent")
            }
        }

    @Test
    fun cancellationOrRevocationBeforeFirstWriteCannotOpenSelectedDocument() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val allowed = AtomicBoolean(true)
                val http =
                    api.authenticatedHttpClient
                        .newBuilder()
                        .addNetworkInterceptor { chain ->
                            chain.proceed(chain.request()).also { allowed.set(false) }
                        }.build()
                val client = SystemOpsClient(api.origin, http, services = api.services)
                val opened = AtomicBoolean()

                fun document() =
                    BackupDocument({}) {
                        opened.set(true)
                        ByteArrayOutputStream()
                    }
                server.enqueue(MockResponse().setBody(Buffer().write(zip())))
                val failed =
                    runCatching {
                        document().use {
                            client.downloadBackup("one.zip", it, "rose") {
                                if (!allowed.get()) throw ApiException("access changed")
                            }
                        }
                    }.exceptionOrNull()
                assertEquals("access changed", failed?.message)
                assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                server.enqueue(MockResponse().setHeadersDelay(1, TimeUnit.SECONDS).setBody(Buffer().write(zip())))
                val job =
                    launch(Dispatchers.IO) {
                        document().use { client.downloadBackup("one.zip", it, "rose") }
                    }
                assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                assertFalse(opened.get())
            }
        }

    @Test
    fun cancelledWhileProviderOpensClosesTheStreamWithoutWritingAndWarnsAboutTheFile() {
        var cancelled = false
        var closed = false
        val sink =
            object : ByteArrayOutputStream() {
                override fun close() {
                    closed = true
                    super.close()
                }
            }
        val document =
            BackupDocument(verify = { if (cancelled) throw CancellationException() }) {
                cancelled = true
                sink
            }
        val failure = runCatching { document.use { it.write(zip()) } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(closed)
        assertEquals(0, sink.size())
        assertTrue(document.failureMessage(requireNotNull(failure)).contains("可能为空或不完整"))
    }

    @Test
    fun documentOpensOnlyOnValidHeaderAndReportsPartialOutputAfterTailFailure() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = SystemOpsClient(api.origin, api.authenticatedHttpClient, services = api.services)
                val zip = zip()
                for (bytes in listOf(ByteArray(32), zip.copyOf(zip.size - 6), zip)) {
                    val sink = ByteArrayOutputStream()
                    var opens = 0
                    val doc =
                        BackupDocument({}) {
                            opens++
                            sink
                        }
                    server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
                    val result = runCatching { doc.use { client.downloadBackup("one.zip", it, "rose") } }
                    if (bytes.size == 32) {
                        assertEquals(0, opens)
                        assertTrue(doc.failureMessage(requireNotNull(result.exceptionOrNull())).contains(BACKUP_UNWRITTEN))
                    } else {
                        assertEquals(1, opens)
                        assertArrayEquals(bytes, sink.toByteArray())
                        if (bytes.size == zip.size) {
                            assertEquals(zip.size.toLong(), result.getOrThrow())
                        } else {
                            assertTrue(doc.failureMessage(requireNotNull(result.exceptionOrNull())).contains("请勿用于恢复"))
                            assertTrue(doc.failureMessage(CancellationException()).contains("请勿用于恢复"))
                        }
                    }
                }
                server.enqueue(MockResponse().setBody(Buffer().write(zip)))
                val denied = BackupDocument({}) { throw SecurityException("private URI") }
                val failure = runCatching { denied.use { client.downloadBackup("one.zip", it, "rose") } }.exceptionOrNull()
                val message = denied.failureMessage(requireNotNull(failure))
                assertTrue(message.contains(BACKUP_UNWRITTEN))
                assertFalse(message.contains("private URI"))
            }
        }
}
