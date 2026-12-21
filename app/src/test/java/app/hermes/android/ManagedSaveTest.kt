package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ManagedSaveTest {
    @get:Rule val cache = TemporaryFolder()
    private val path = "/reports/month.txt"
    private var expected = MAX_COMPOSER_ATTACHMENT_BYTES + 65537L
    private val oldLimit = 256L * 1024 * 1024

    private fun row(size: Long) =
        Part.Tool(
            "op",
            "write_file",
            "completed",
            "",
            """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":$size,"verified":true}""",
            1L,
            false,
            serverMessageId = 21L,
        )

    private fun item(size: Long = expected) = requireNotNull(ServerDelivery.from(row(size))?.artifact("rose", "s1", "整理", 11))

    @Test fun fullReceiptSurvivesReloadEvenWhenBytesCannotBeStagedOrForwarded() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        for (size in listOf(MAX_COMPOSER_ATTACHMENT_BYTES + 1L, oldLimit - 1, oldLimit, oldLimit + 1, 1L shl 33, Long.MAX_VALUE)) {
            val receipt = row(size)
            val message = ChatMsg("assistant", listOf(receipt), serverId = 21)
            val files = privateReplyRows(listOf(message), null, "rose", "s1", false)
            val artifact = files.getValue(0).generated.single()
            val index = LibraryArtifactIndex(prefs, "a$size")
            assertTrue(index.recordDeliveries(listOf(artifact)))
            val restored = LibraryArtifactIndex(prefs, "a$size").all().single()
            val ref = requireNotNull(restored.deliveryReference())
            assertEquals(size, ref.size)
            assertTrue(ref.large)
            assertEquals(size != Long.MAX_VALUE, ref.canStage)
            assertTrue(restored.subtitle.contains("原会话"))
            assertNull(restored.transferContent())
            assertFalse(prefs.all.toString().contains("/reports/"))
            assertTrue(privateReplyRows(listOf(message.copy(serverId = 22)), null, "rose", "s1", false).isEmpty())
            assertFalse(restored.accessibleInLibrary({ true }, { _, _ -> true }, { _, _ -> emptySet() }, { null }))
        }
        assertFalse(requireNotNull(item(MAX_COMPOSER_ATTACHMENT_BYTES.toLong()).deliveryReference()).large)
        assertFalse(hasManagedSpace(expected + MANAGED_SPACE_RESERVE - 1, expected))
        assertTrue(hasManagedSpace(expected + MANAGED_SPACE_RESERVE, expected))
        assertFalse(hasManagedSpace(Long.MIN_VALUE, expected))
        assertFalse(hasManagedSpace(Long.MAX_VALUE, Long.MAX_VALUE))
        assertTrue(hasManagedSpace(Long.MAX_VALUE, Long.MAX_VALUE - MANAGED_SPACE_RESERVE))
        assertFalse(hasManagedSpace(oldLimit + MANAGED_SPACE_RESERVE, oldLimit + 1))
    }

    private val allowed = AtomicBoolean(true)
    private val latest = AtomicBoolean(true)
    private val versions = mutableMapOf<String, String>()
    private var actualSize = expected
    private var declared = -1L
    private var mime = "text/plain"
    private var fileName = "month.txt"
    private var stamp = "v1"
    private var observedPath = path
    private var content = 65
    private var crlfTail = false
    private var code = 200
    private var disconnect = false
    private var afterRead: () -> Unit = {}
    private var wired = 0L
    private var written = 0L
    private var opened = 0
    private var expanded = 0
    private var calls = 0

    /** Unknown length models the native SSH StreamingResponse. Never build a whole file in memory. */
    private fun stream(): ResponseBody =
        object : ResponseBody() {
            override fun contentType() = mime.toMediaType()

            override fun contentLength() = declared

            private val bytes = ByteArray(8192) { content.toByte() }
            private val input =
                object : Source {
                    override fun read(
                        sink: Buffer,
                        byteCount: Long,
                    ): Long {
                        if (disconnect && wired > 0) throw IOException("disconnected")
                        if (wired == actualSize) return -1L
                        val count = minOf(actualSize - wired, byteCount, bytes.size.toLong()).toInt()
                        if (crlfTail && wired + count > actualSize - 2) {
                            val chunk = bytes.copyOf(count)
                            if (wired <= actualSize - 2) chunk[(actualSize - 2 - wired).toInt()] = 13
                            if (wired + count == actualSize) chunk[count - 1] = 10
                            sink.write(chunk)
                        } else {
                            sink.write(bytes, 0, count)
                        }
                        wired += count
                        afterRead()
                        return count.toLong()
                    }

                    override fun close() = Unit

                    override fun timeout() = Timeout.NONE
                }.buffer()

            override fun source() = input
        }

    private val transport =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                verifyNativeWriteGuard(request)
                calls++
                val url = request.url
                assertEquals("rose", url.queryParameter("profile"))
                if (url.encodedPath != "/api/files") {
                    assertEquals("s1", url.queryParameter("session_id"))
                    assertEquals(path, url.queryParameter("path"))
                }
                val response =
                    Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("fixture")
                val json = "application/json".toMediaType()
                val body =
                    when (url.encodedPath) {
                        "/api/files" ->
                            """{"path":"/reports","root":"/reports","locked_root":"/reports","can_change_path":false}""".toResponseBody(
                                json,
                            )
                        "/api/fs/stat" -> """{"path":"$observedPath","size":$expected,"stamp":"$stamp"}""".toResponseBody(json)
                        "/api/fs/download" -> {
                            response.code(code).header("Content-Disposition", "attachment; filename=\"$fileName\"")
                            stream()
                        }
                        else -> error("unexpected endpoint")
                    }
                response.body(body).build()
            }.build()
    private val client =
        ServerDeliveryClient(
            "https://fixture.invalid/".toHttpUrl(),
            transport,
            expand = { bot, session, id, verify ->
                verify()
                expanded++
                assertEquals("rose", bot)
                assertEquals("s1", session)
                assertEquals(21L, id)
                ExpandedMessageResult.Loaded(SessionMessage("tool", row(expected).result, toolName = "write_file", serverId = id))
            },
            permission = { _, _ -> allowed::get },
            versions =
                DeliveryVersions(versions::get) { key, value ->
                    versions[key] = value
                    true
                },
            currentReceipt = { latest.get() },
        )

    private suspend fun prepare() = client.prepareManagedSave(item(), cache.root) { true }

    private fun destination(afterWrite: () -> Unit = {}): OutputStream {
        opened++
        return object : OutputStream() {
            override fun write(b: Int) = error("unexpected single-byte write")

            override fun write(
                b: ByteArray,
                off: Int,
                len: Int,
            ) {
                assertTrue(len in 1..32768)
                assertEquals(content.toByte(), b[off])
                written += len
                afterWrite()
            }
        }
    }

    private fun clean() =
        assertTrue(
            cache.root
                .listFiles()
                .orEmpty()
                .isEmpty(),
        )

    @Test fun aRealScratchFileLargerThanTheFormerLimitIsVerifiedAndCopiedWithoutAllocatingItsContents() =
        runBlocking {
            expected = oldLimit + 1L
            content = 'X'.code
            actualSize = expected
            declared = expected
            prepare().write({}, {
                assertEquals(expected, wired)
                assertEquals(0L, written)
                destination()
            })
            assertEquals(expected, written)
            assertEquals("97176bdc189cd0d9546be75102ce6cf0d32349224b4fee009a8eb9cb78bbdefe", versions.values.single())
            assertEquals(1, opened)
            clean()
        }

    @Test fun randomAccessChecksPreserveOffsetsBeyondTheSignedIntegerRange() {
        val length = (1L shl 33) + 51
        val xref = length - 2048

        fun index(offset: Long) =
            DeliveryView(length) { start, count ->
                assertTrue(count in 1..1024)
                when (start) {
                    0L -> "%PDF-".encodeToByteArray()
                    length - 1024 -> "startxref\n$offset\n%%EOF\n".padStart(count).encodeToByteArray()
                    xref -> "xref\n".padEnd(count).encodeToByteArray()
                    else -> ByteArray(count)
                }
            }
        assertTrue(index(xref).pdfIndex())
        assertFalse(index(xref - 1).pdfIndex())
        assertFalse(index(Long.MAX_VALUE).pdfIndex())
    }

    @Test fun chunkedResponseIsCheckedBeforeAnyDestinationWriteAndUsesTheExistingVersionPin() =
        runBlocking {
            val prepared = prepare()
            assertEquals(0L, wired)
            prepared.write({}, {
                assertEquals(expected, wired)
                assertEquals(3, expanded)
                assertEquals(1, versions.size)
                destination()
            })
            assertEquals(expected, written)
            assertTrue(runCatching { prepared.write({}, { destination() }) }.isFailure)
            wired = 0
            content++
            assertTrue(runCatching { prepare().write({}, { destination() }) }.isFailure)
            assertEquals(1, opened)
            clean()
        }

    @Test fun uploadBudgetDoesNotBecomeAnInMemoryDownloadOrAnUnboundedDiskRequest() =
        runBlocking {
            assertTrue(runCatching { client.download(item()) { true } }.isFailure)
            assertTrue(runCatching { client.prepareManagedSave(item(Long.MAX_VALUE), cache.root) { true } }.isFailure)
            assertEquals(0, calls)
            assertEquals(0, expanded)
            clean()
        }

    @Test fun changedStampOrPathAfterPickerDoesNotReachTheDestination() =
        runBlocking {
            val original = prepare()
            stamp = "v2"
            assertTrue(runCatching { original.write({}, { destination() }) }.isFailure)
            observedPath = "/other/month.txt"
            assertTrue(runCatching { prepare() }.isFailure)
            assertEquals(0L, wired)
            assertEquals(0, opened)
            clean()
        }

    @Test fun originalWriteMismatchNeverOpensADestinationEvenBeforeTheFirstDownload() =
        runBlocking {
            val recorded = item().copy(writeDigest = "a".repeat(64))
            val plan = client.prepareManagedSave(recorded, cache.root) { true }
            val error = runCatching { plan.write({}, { destination() }) }.exceptionOrNull()
            assertTrue(error is ApiException && error.message.orEmpty().contains("原始写入"))
            assertEquals(expected, wired)
            assertEquals(0, opened)
            assertTrue(versions.isEmpty())
            clean()
        }

    @Test fun preservedCrLfIsVerifiedAtStreamingSizeEvenWithAnUnchangedStamp() =
        runBlocking {
            val text = "A".repeat(expected.toInt() - 2) + "\n"
            val proof = HistoryWriteProof.compute(20L, text)
            val part = row(expected).copy(writeProof = proof)
            val recorded = requireNotNull(ServerDelivery.from(part)?.artifact("rose", "s1", "整理", 11))
            val before = stamp
            val first = client.prepareManagedSave(recorded, cache.root) { true }
            assertTrue(runCatching { first.write({}, { destination() }) }.isFailure)
            assertEquals(0, opened)
            assertTrue(versions.isEmpty())
            wired = 0L
            crlfTail = true
            val second = client.prepareManagedSave(recorded, cache.root) { true }
            second.write({}, { destination() })
            assertEquals(expected, wired)
            assertEquals(expected, written)
            assertEquals(1, opened)
            assertEquals(before, stamp)
            assertEquals(phoneTextDigest(text.dropLast(1) + "\r\n"), versions.values.single())
            clean()
        }

    @Test fun lostPermissionOrNewerReceiptStopsTheNextChunkAndCannotResume() =
        runBlocking {
            for (guard in listOf(allowed, latest)) {
                wired = 0
                afterRead = { guard.set(false) }
                val plan = prepare()
                assertTrue(runCatching { plan.write({}, { destination() }) }.isFailure)
                assertTrue(wired in 1..32768L)
                guard.set(true)
                assertTrue(runCatching { plan.write({}, { destination() }) }.isFailure)
                assertEquals(0, opened)
                clean()
            }
        }

    @Test fun invalidBodiesNeverOpenTheProviderOrLeaveAScratchCopy() =
        runBlocking {
            suspend fun reject() {
                wired = 0
                assertTrue(runCatching { prepare().write({}, { destination() }) }.isFailure)
                assertEquals(0, opened)
                assertTrue(versions.isEmpty())
                clean()
            }
            actualSize = expected - 1
            reject()
            actualSize = expected + 1
            reject()
            actualSize = expected
            declared = expected + 1
            reject()
            declared = expected
            code = 206
            reject()
            code = 200
            mime = "text/html"
            reject()
            mime = "text/plain"
            fileName = "other.txt"
            reject()
            fileName = "month.txt"
            content = 0
            reject()
            content = 65
            disconnect = true
            reject()
            disconnect = false
            afterRead = { stamp = "changed" }
            reject()
        }

    @Test fun cancellationAndLossDuringWriteDoNotPublishAnyFurtherBytes() =
        runBlocking {
            val pending = prepare()
            val worker =
                async {
                    val running = this
                    pending.write({}, { destination() }) { stage, count ->
                        if (stage == "下载" && count > 0L) running.cancel()
                    }
                }
            assertTrue(runCatching { worker.await() }.exceptionOrNull() is CancellationException)
            assertEquals(0, opened)
            clean()
            wired = 0
            assertTrue(
                runCatching {
                    prepare().write({}, { destination { allowed.set(false) } })
                }.isFailure,
            )
            assertTrue(written in 1..32768L)
            assertEquals(1, opened)
            clean()
        }

    @Test fun regrantWhilePickerIsOpenAndFailedDestinationWritesPreserveTheOriginal() =
        runBlocking {
            val grants = DeliveryRevocations()
            val before = grants.capture("rose", setOf("s1", "older"))
            val picked = PendingDelivery("account", prepare(), before) { _, _ -> }
            grants.revoke("rose", "older")
            assertTrue(grants.capture("rose", setOf("s1", "older"))())
            assertTrue(runCatching { picked.write({ "account" }) { destination() } }.isFailure)
            assertEquals(0L, wired)
            assertEquals(0, opened)
            assertTrue(
                runCatching {
                    prepare().write({}, { destination { throw IOException("no space") } })
                }.isFailure,
            )
            assertTrue(written in 1..32768L)
            clean()
        }

    @Test fun fileValidationRejectsFalseImageSignaturesDamagedDocumentsAndBinaryText() {
        val file = cache.newFile()

        fun valid(
            name: String,
            content: ByteArray,
        ): Boolean {
            file.writeBytes(content)
            return runCatching {
                FileChannel.open(file.toPath()).use {
                    it.verifyManagedFormat(name, requireNotNull(generatedMime(name))) {}
                }
            }.isSuccess
        }
        val raw = "这是测试".encodeToByteArray()
        assertTrue(valid("draft.md", raw))
        assertFalse(valid("draft.txt", raw + byteArrayOf(-1)))
        assertFalse(valid("draft.txt", raw + byteArrayOf(0)))
        assertFalse(valid("image.png", raw))
        assertFalse(valid("image.jpg", byteArrayOf(-1, -40, -1) + raw))
        assertFalse(valid("document.pdf", "%PDF-1.7\n".encodeToByteArray()))
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for (part in listOf("[Content_Types].xml", "word/document.xml")) {
                zip.putNextEntry(ZipEntry(part))
                zip.write("<document/>".encodeToByteArray())
                zip.closeEntry()
            }
        }
        val office = output.toByteArray()
        assertTrue(valid("document.docx", office))
        assertFalse(valid("document.xlsx", office))
        assertFalse(valid("document.docx", office.copyOf(office.size - 1)))
        office[51] = (office[51].toInt() xor 1).toByte()
        assertFalse(valid("document.docx", office))
    }
}
