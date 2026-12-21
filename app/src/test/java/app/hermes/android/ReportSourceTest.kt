package app.hermes.android

import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.buffer
import okio.sink
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

class ReportSourceTest {
    @get:Rule val cache = TemporaryFolder()
    private val path = "C:\\Dev\\报告\\q+1.md"
    private var allowed = true
    private val lease = DeliveryLease { allowed }

    @Test fun clippedPreviewAndChunkedJsonPreserveOriginalScalarsControlsBomAndCrLf() =
        runBlocking {
            val text = "\ufeff" + "a".repeat(4094) + "🧭" + "\n\r\t\"\\\u0001" + "界".repeat(10500) + "🧵\r\n"
            val raw = text.encodeToByteArray()
            val excerpt = raw.inputStream().readReportSnapshot(raw.size.toLong(), lease, null)
            assertEquals(4095, excerpt.excerpt.length)
            assertTrue(excerpt.truncated)
            assertTrue(text.startsWith(excerpt.excerpt))
            cache.root.withDeliveryStage { stage, _ ->
                val snapshot = raw.inputStream().readReportSnapshot(raw.size.toLong(), lease, stage)
                assertEquals(phoneTextDigest(text), snapshot.digest)
                assertEquals(snapshot.digest, excerpt.digest)
                val body = ReportRequestBody(path, "s1", ReportFormat.Word, stage, snapshot, lease)
                assertTrue(body.isOneShot())
                val out = Buffer()
                body.writeTo(out)
                assertEquals(body.contentLength(), out.size)
                val posted = JSONObject(out.readUtf8())
                assertEquals(path, posted.getString("path"))
                assertEquals("s1", posted.getString("session_id"))
                assertEquals("docx", posted.getJSONArray("formats").getString(0))
                assertEquals(text, posted.getString("content"))
            }
            assertTrue(
                cache.root
                    .list()
                    .orEmpty()
                    .isEmpty(),
            )
        }

    @Test fun atEightMiBTheFullSnapshotIsSubmittedWithoutKeepingItsBytesInThePreview() =
        runBlocking {
            val size = MAX_REPORT_SOURCE_BYTES
            val input =
                object : InputStream() {
                    var left = size

                    override fun read(): Int = error("use bounded reads")

                    override fun read(
                        bytes: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        if (left == 0L) return -1
                        assertTrue(length in 1..32768)
                        val n = minOf(left, length.toLong()).toInt()
                        bytes.fill('R'.code.toByte(), offset, offset + n)
                        left -= n
                        return n
                    }
                }
            cache.root.withDeliveryStage { stage, _ ->
                val snapshot = input.readReportSnapshot(size, lease, stage)
                assertEquals(size, stage.size())
                assertEquals(4096, snapshot.excerpt.length)
                assertTrue(snapshot.truncated)
                val body = ReportRequestBody(path, "s1", ReportFormat.Pdf, stage, snapshot, lease)
                val sent = temporaryJson()
                sent.sink().buffer().use { body.writeTo(it) }
                assertEquals(body.contentLength(), sent.length())
                val hash = MessageDigest.getInstance("SHA-256")
                sent.inputStream().buffered().use { request ->
                    val prefix = ByteArray((sent.length() - size - 2L).toInt())
                    assertEquals(prefix.size, request.read(prefix))
                    assertTrue(prefix.decodeToString().endsWith("\"content\":\""))
                    val chunk = ByteArray(16384)
                    var left = size
                    while (left > 0) {
                        val n = request.read(chunk, 0, minOf(left, chunk.size.toLong()).toInt())
                        assertTrue(n > 0)
                        hash.update(chunk, 0, n)
                        left -= n
                    }
                    assertEquals('"'.code, request.read())
                    assertEquals('}'.code, request.read())
                    assertEquals(-1, request.read())
                }
                assertEquals(snapshot.digest, hash.digest().joinToString("") { "%02x".format(it) })
                assertTrue(sent.delete())
            }
            assertTrue(
                cache.root
                    .list()
                    .orEmpty()
                    .isEmpty(),
            )
        }

    private fun temporaryJson() = cache.newFile("posted.json")

    @Test fun malformedOrUnboundedMarkdownNeverBecomesAnApprovedSnapshot() {
        val text = "text".encodeToByteArray()
        for ((data, size) in listOf(
            text to MAX_REPORT_SOURCE_BYTES + 1,
            text to 3L,
            text to 5L,
            text to 0L,
            byteArrayOf(0) to 1L,
            byteArrayOf(-1) to 1L,
            "  \n".encodeToByteArray() to 3L,
        )) {
            assertTrue(runCatching { data.inputStream().readReportSnapshot(size, lease, null) }.exceptionOrNull() is ApiException)
        }
    }

    @Test fun changedScratchOrRevocationCannotFinishAValidPost() =
        runBlocking {
            val raw = "a".repeat(120000).encodeToByteArray()
            cache.root.withDeliveryStage { stage, _ ->
                val snapshot = raw.inputStream().readReportSnapshot(raw.size.toLong(), lease, stage)
                val body = ReportRequestBody(path, "s1", ReportFormat.Pdf, stage, snapshot, lease)
                stage.write(ByteBuffer.wrap(byteArrayOf(66)), 90000L)
                val attempted = Buffer()
                assertTrue(runCatching { body.writeTo(attempted) }.isFailure)
                assertTrue(attempted.size < body.contentLength())
                assertFalse(attempted.readUtf8().endsWith("\"}"))
                allowed = false
                assertTrue(runCatching { body.writeTo(attempted) }.isFailure)
                assertEquals(0L, attempted.size)
            }
            assertTrue(
                cache.root
                    .list()
                    .orEmpty()
                    .isEmpty(),
            )
        }
}
