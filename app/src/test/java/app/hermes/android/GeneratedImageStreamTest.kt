package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.util.Base64
import java.util.Collections

class GeneratedImageStreamTest {
    @get:Rule val cache = TemporaryFolder()
    private val path = "/srv/lab/images/example.png"
    private val receipt =
        SessionMessage(
            "tool",
            """{"image":"$path","success":true}""",
            toolName = "image_generate",
            serverId = 45,
        )
    private val file = requireNotNull(ServerDelivery.from(receipt)?.artifact("rose", "s1", "Picture", 11))
    private val json = "application/json".toMediaType()
    private val versions = mutableMapOf<String, String>()
    private var size = MAX_NATIVE_IMAGE_BYTES
    private var active = true
    private var checks = 0
    private var requests = 0

    /** Synthesize just the PNG header, filler and end marker in bounded reads.
     * No bitmap is going to be allocated or decoded by a save. */
    private fun imageBody(size: Long): ResponseBody {
        val start = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0)
        val end = byteArrayOf(0, 0, 0, 0, 73, 69, 78, 68, -82, 66, 96, -126)
        val filler = size - start.size - end.size
        val base = Base64.getEncoder()
        val prefix = "{\"data_url\":\"data:image/png;base64," + base.encodeToString(start)
        val suffix = base.encodeToString(ByteArray((filler % 3).toInt()) + end) + "\"}"
        val blocks =
            object : InputStream() {
                var left = filler / 3 * 4

                override fun read(): Int = error("large body should be read in chunks")

                override fun read(
                    bytes: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (left == 0L) return -1
                    val count = minOf(left, len.toLong(), 8192L).toInt()
                    bytes.fill(65, off, off + count)
                    left -= count
                    return count
                }
            }
        val input =
            SequenceInputStream(
                Collections.enumeration(
                    listOf(prefix.byteInputStream(), blocks, suffix.byteInputStream()),
                ),
            )
        return object : ResponseBody() {
            private val buffered = input.source().buffer()

            override fun contentType() = json

            override fun contentLength() = -1L

            override fun source() = buffered
        }
    }

    private fun response(
        request: Request,
        body: ResponseBody,
    ) = Response
        .Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("fixture")
        .body(body)
        .build()

    private val client =
        ServerDeliveryClient(
            "https://fixture.invalid/".toHttpUrl(),
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    verifyNativeWriteGuard(req)
                    assertEquals("GET", req.method)
                    assertEquals("/api/media", req.url.encodedPath)
                    assertEquals("rose", req.url.queryParameter("profile"))
                    assertEquals(path, req.url.queryParameter("path"))
                    requests++
                    response(req, imageBody(size))
                }.build(),
            expand = { _, _, _, guard ->
                guard()
                checks++
                ExpandedMessageResult.Loaded(receipt)
            },
            permission = { _, _ -> { active } },
            versions =
                DeliveryVersions(versions::get) { key, value ->
                    versions[key] = value
                    true
                },
        )

    @Test
    fun nativeLimitIsIndependentOfPreviewAndOneExtraDecodedByteDoesNotReachTheDestination() =
        runBlocking {
            val ref = requireNotNull(file.deliveryReference())
            assertTrue(ref.media && ref.canStage)
            assertFalse(ref.large)
            assertTrue(runCatching { client.download(file) { true } }.isFailure)
            assertTrue(versions.isEmpty())
            var written = 0L
            val out =
                object : OutputStream() {
                    override fun write(b: Int) = error("unexpected single-byte write")

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        assertTrue(len in 1..32768)
                        written += len
                    }
                }
            val pending = client.prepareManagedSave(file, cache.root) { true }
            assertEquals(1, requests)
            pending.write({}, { out })
            assertEquals(MAX_NATIVE_IMAGE_BYTES, written)
            assertEquals(4, checks)
            assertEquals(1, versions.size)
            size++
            versions.clear()
            var opened = false
            val failure =
                runCatching {
                    client.prepareManagedSave(file, cache.root) { true }.write({}, {
                        opened = true
                        out
                    })
                }.exceptionOrNull()
            assertTrue(failure is ApiException && failure.message.orEmpty().contains("25 MiB"))
            assertFalse(opened)
            assertTrue(versions.isEmpty())
            assertTrue(
                cache.root
                    .list()
                    .orEmpty()
                    .isEmpty(),
            )
        }

    @Test
    fun missingQuoteDuplicateFieldExtraDataWrongMimeOrNonBase64AreNotAnImage() {
        val start = """{"data_url":"data:image/png;base64,"""
        val valid = start + "YWJiZA==\"}"
        val request = Request.Builder().url("https://fixture.invalid").build()

        fun accepted(value: String) =
            runCatching {
                response(request, value.toResponseBody(json)).use {
                    it.readGeneratedImage("image/png", 12, {}) { stream ->
                        assertEquals("abbd", stream.readBytes().decodeToString())
                    }
                }
            }.isSuccess
        assertTrue(accepted(valid))
        for (invalid in listOf(
            valid.dropLast(1),
            valid.replace("==", "==ABC"),
            valid.replace("png", "gif"),
            valid.replace("==", ""),
            valid.replace("Y", "$"),
            valid.dropLast(1) + ",\"data_url\":\"another\"}",
            valid + "{}",
        )) {
            assertFalse(accepted(invalid))
        }
    }

    @Test
    fun withdrawalInTheMiddleOfMediaDownloadDoesNotOpenTheDestination() =
        runBlocking {
            var opened = false
            val failure =
                runCatching {
                    val transfer = client.prepareManagedSave(file, cache.root) { true }
                    transfer.write({}, {
                        opened = true
                        error("must not open")
                    }) { phase, count ->
                        if (phase == "下载" && count > 0) active = false
                    }
                }.exceptionOrNull()
            assertTrue(failure is ApiException && failure.httpCode == 403)
            assertFalse(opened)
            assertTrue(versions.isEmpty())
            assertTrue(
                cache.root
                    .list()
                    .orEmpty()
                    .isEmpty(),
            )
        }
}
