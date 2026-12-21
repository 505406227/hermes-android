package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString.Companion.toByteString
import okio.buffer
import okio.source
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The original receipt is for Markdown only. The binary files below come
 * from separate export receipts, never a fictitious write_file binary. */
class ReportDeliveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val source = "/reports/demo.md"
    private val tool =
        SessionMessage(
            "tool",
            """{"resolved_path":"$source","files_modified":["$source"],"bytes_written":7}""",
            toolName = "write_file",
            serverId = 8,
        )
    private val original = requireNotNull(ServerDelivery.from(tool))
    private val item = requireNotNull(original.artifact("rose", "s1", "report", 1L))
    private val grants = DeliveryRevocations()
    private val text = "# title"
    private val preview = ReportPreview(item, DeliveryLease(grants.capture("rose", setOf("s1"))), text, phoneTextDigest(text), emptyMap())
    private val versions = mutableMapOf<String, String>()
    private val memory = mutableMapOf<String, String>()
    private val ledger =
        ReportLedger(memory::get) { key, marker ->
            if (marker == null) memory.remove(key) else memory[key] = marker
            true
        }
    private var stamp = "draft"
    private var gets = 0
    private var pdfAllowed = true
    private var pdfOpened = 0
    private var pdfClosed = 0
    private lateinit var output: File
    private lateinit var receipt: PublishedReport
    private val stage by lazy { temporary.newFolder() }

    private fun client(): ReportExports {
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    verifyNativeWriteGuard(request)
                    val url = request.url
                    check(request.method == "GET" && url.queryParameter("profile") == item.profile)
                    val path = receipt.resolve(original)
                    if (url.encodedPath != "/api/files") {
                        check(url.queryParameter("session_id") == item.sessionId && url.queryParameter("path") == path)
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
                                """{"path":"/reports","root":"/reports","locked_root":"/reports","can_change_path":false}"""
                                    .toResponseBody(json)
                            "/api/fs/stat" -> """{"path":"$path","size":${output.length()},"stamp":"$stamp"}""".toResponseBody(json)
                            "/api/fs/download" -> {
                                gets++
                                response.header("Content-Disposition", "attachment; filename=\"${receipt.name}\"")
                                output.source().buffer().asResponseBody(receipt.mime.toMediaType(), output.length())
                            }
                            else -> error("unexpected request")
                        }
                    response.body(body).build()
                }.build()
        val files =
            ServerDeliveryClient(
                "https://fixture.invalid/".toHttpUrl(),
                transport,
                expand = { bot, session, row, verify ->
                    verify()
                    check(bot == item.profile && session == item.sessionId && row == item.messageId)
                    ExpandedMessageResult.Loaded(tool)
                },
                permission = { bot, session -> grants.capture(bot, setOf(session)) },
                versions =
                    DeliveryVersions(versions::get) { key, value ->
                        versions[key] = value
                        true
                    },
                pdfReader = { path ->
                    check(path.length() == 0L)
                    object : StagedPdfReader {
                        private val input = path.inputStream()

                        override fun readable(): Boolean {
                            pdfOpened++
                            return input.read() == '%'.code && pdfAllowed
                        }

                        override fun close() {
                            pdfClosed++
                            input.close()
                        }
                    }
                },
            )
        return ReportExports(files, ledger, stage)
    }

    private fun publish(
        format: ReportFormat,
        file: File,
    ) {
        output = file
        val ext = format.extension
        val dir = "/reports/demo-export"
        val response =
            JSONObject(
                """{"ok":true,"out_dir":"$dir","snapshot_sha256":"${preview.digest}","requested":["$ext"],""" +
                    """"formats":{"$ext":{"available":true}},"outputs":{"$ext":{"path":"$dir/demo.$ext","verified":true,"images":0}}}""",
            )
        receipt = requireNotNull(PublishedReport.verified(response, original, preview, format))
        memory[ledger.key(preview, format)] = receipt.marker
    }

    private suspend fun prepare() = client().prepareSave(preview, receipt) { true }

    private fun File.digest(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val chunk = ByteArray(32768)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                digest.update(chunk, 0, count)
            }
        }
        return digest.digest().toByteString().hex()
    }

    private fun word(
        file: File,
        value: Int,
    ) {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.setLevel(0)
            zip.putNextEntry(ZipEntry("[Content_Types].xml"))
            zip.write("<Types/>".encodeToByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write("<document>".encodeToByteArray())
            val block = ByteArray(32768) { value.toByte() }
            repeat(MAX_COMPOSER_ATTACHMENT_BYTES / block.size + 2) { zip.write(block) }
            zip.write("</document>".encodeToByteArray())
            zip.closeEntry()
        }
        assertTrue(file.length() > MAX_COMPOSER_ATTACHMENT_BYTES)
    }

    @Test fun exportedWordStreamsThroughAColdReceiptAndPinsOnlyTheCompleteOutput() =
        runBlocking {
            val file = temporary.newFile()
            word(file, 'A'.code)
            publish(ReportFormat.Word, file)
            val plan = prepare()
            val destination = temporary.newFile()
            assertEquals(file.length(), plan.size)
            assertEquals(0, gets)
            plan.write({}, { destination.outputStream() })
            assertEquals(1, gets)
            assertEquals(file.digest(), versions.values.single())
            assertEquals(file.digest(), destination.digest())
            assertTrue(runCatching { plan.write({}, { error("reused") }) }.isFailure)
            assertTrue(stage.list().orEmpty().isEmpty())
            val previous = file.length()
            word(file, 'B'.code)
            assertEquals(previous, file.length())
            var opened = false
            val failed =
                runCatching {
                    prepare().write({}, {
                        opened = true
                        OutputStream.nullOutputStream()
                    })
                }.exceptionOrNull()
            assertTrue(failed is ApiException && failed.message.orEmpty().contains("上次取回"))
            assertFalse(opened)
            assertTrue(stage.list().orEmpty().isEmpty())
        }

    @Test fun largePdfMustPassBothIndexAndRendererBeforePinningOrWriting() =
        runBlocking {
            val pdf = temporary.newFile()
            pdf.outputStream().use { out ->
                out.write("%PDF-1.7\n".encodeToByteArray())
                val padding = ByteArray(32768) { ' '.code.toByte() }
                repeat(MAX_COMPOSER_ATTACHMENT_BYTES / padding.size + 2) { out.write(padding) }
                val xref = pdf.length()
                out.write("xref\n0 1\n0000000000 65535 f\ntrailer\n<< /Size 1 >>\nstartxref\n$xref\n%%EOF\n".encodeToByteArray())
            }
            publish(ReportFormat.Pdf, pdf)
            pdfAllowed = false
            val denied = runCatching { prepare().write({}, { error("not readable") }) }.exceptionOrNull()
            assertTrue(denied is ApiException && denied.message.orEmpty().contains("PDF"))
            assertEquals(1, pdfOpened)
            assertEquals(1, pdfClosed)
            assertTrue(versions.isEmpty())
            pdfAllowed = true
            val destination = temporary.newFile()
            prepare().write({}, { destination.outputStream() })
            assertEquals(2, pdfOpened)
            assertEquals(2, pdfClosed)
            assertEquals(pdf.digest(), destination.digest())
            assertEquals(pdf.digest(), versions.values.single())
            assertTrue(stage.list().orEmpty().isEmpty())
        }

    @Test fun pickerCannotAdoptAReplacementExportRestoredPermissionOrChangedStat() =
        runBlocking {
            val file = temporary.newFile().apply { writeText(text) }
            publish(ReportFormat.Markdown, file)
            val old = prepare()
            publish(ReportFormat.Markdown, file)
            assertTrue(runCatching { old.write({}, { error("stale receipt") }) }.isFailure)
            val newer = prepare()
            stamp = "changed"
            assertTrue(runCatching { newer.write({}, { error("changed output") }) }.isFailure)
            val revoked = prepare()
            grants.revoke("rose", "s1")
            assertTrue(grants.capture("rose", setOf("s1"))())
            assertTrue(runCatching { revoked.write({}, { error("revoked") }) }.isFailure)
            assertEquals(0, gets)
            assertTrue(versions.isEmpty())
            assertTrue(stage.list().orEmpty().isEmpty())
        }

    @Test fun markdownExportMustMatchTheApprovedSnapshotAndAnInterruptedTransferCannotPublish() =
        runBlocking {
            val file = temporary.newFile().apply { writeText("# wrong") }
            publish(ReportFormat.Markdown, file)
            val rejected = runCatching { prepare().write({}, { error("changed") }) }.exceptionOrNull()
            assertTrue(rejected is ApiException)
            assertEquals(1, gets)
            assertTrue(versions.isEmpty())
            file.writeText(text)
            val pending = PendingDelivery("owner", prepare(), { true }) { _, _ -> }
            pending.write({ "owner" }) { OutputStream.nullOutputStream() }
            assertTrue(pending.allowed("owner"))
            publish(ReportFormat.Markdown, file)
            assertFalse(pending.allowed("owner"))
            assertTrue(stage.list().orEmpty().isEmpty())
        }
}
