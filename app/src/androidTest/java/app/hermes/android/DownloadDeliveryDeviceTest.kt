package app.hermes.android

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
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
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private fun InputStream.fingerprint(): String =
    use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(32768)
        while (true) {
            val count = input.read(block)
            if (count == -1) break
            digest.update(block, 0, count)
        }
        digest.digest().toByteString().hex()
    }

internal fun Context.nativeReportFixture(ext: String): File? {
    require(ext == "docx" || ext == "pdf" || ext == "md")
    val expected = InstrumentationRegistry.getArguments().getString("report_sha256_$ext") ?: return null
    return File(cacheDir.canonicalFile, "verified-report.$ext").also {
        check(it.canonicalFile == it && it.isFile && it.inputStream().fingerprint() == expected)
        if (ext == "md") check(it.length() in 1L..65536L)
    }
}

/** Disposable Android 14+ test device. Only this test's random filenames in
 * our own Downloads subfolder may be opened or removed by the fixture. */
class DownloadDeliveryDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = app.contentResolver
    private val prefs = app.getSharedPreferences(PENDING_DOWNLOADS, Context.MODE_PRIVATE)
    private val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
    private val collection = MediaStore.Downloads.getContentUri(volume)
    private val prefix = "hermes-test-" + UUID.randomUUID()
    private val name = "$prefix.txt"
    private val mime = "text/plain"
    private val folder = Environment.DIRECTORY_DOWNLOADS + "/Hermes/"
    private val owner = "synthetic-owner"

    private fun uri(item: PendingDownloadRow) = MediaStore.Downloads.getContentUri(volume, item.id)

    /** This fixture exercises Android with an already confirmed server report.
     * A supplied native file is read only from the app cache and must match
     * its separately supplied digest. No file is uploaded or opened externally. */
    private suspend fun saveReport(
        format: ReportFormat,
        generate: (File) -> Unit,
    ) {
        val ext = format.extension
        val native = app.nativeReportFixture(ext)
        val fixture = native ?: File.createTempFile(prefix, ".$ext", app.cacheDir)
        val privateCache = File(app.cacheDir, "$prefix-cache")
        check(privateCache.mkdir())
        val store = app.getSharedPreferences("reports-$prefix", Context.MODE_PRIVATE)
        try {
            if (native == null) generate(fixture)
            assertTrue(fixture.length() > MAX_COMPOSER_ATTACHMENT_BYTES)
            val input = "/reports/$prefix.md"
            val text = "# test"
            val tool =
                SessionMessage(
                    "tool",
                    """{"resolved_path":"$input","bytes_written":${text.length},"files_modified":["$input"]}""",
                    toolName = "write_file",
                    serverId = 4L,
                )
            val original = requireNotNull(ServerDelivery.from(tool))
            val item = requireNotNull(original.artifact("rose", "s1", "report", 1L))
            val grants = DeliveryRevocations()
            val capture = grants.capture(item.profile, setOf(item.sessionId))
            val preview = ReportPreview(item, DeliveryLease(capture), text, phoneTextDigest(text), emptyMap())
            val ledger = ReportLedger(store)
            val key = ledger.key(preview, format)
            ledger.persist(key, "v2::0:" + UUID.randomUUID().toString().replace("-", ""))
            val restored = ReportLedger(store)
            val published = requireNotNull(PublishedReport.restore(item, format, restored.state(preview, format)))
            val path = published.resolve(original)
            val json = "application/json".toMediaType()
            var downloads = 0
            val http =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        verifyNativeWriteGuard(request)
                        val url = request.url
                        check(request.method == "GET" && url.queryParameter("profile") == item.profile)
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
                        val body =
                            when (url.encodedPath) {
                                "/api/files" ->
                                    """{"path":"/reports","root":"/reports","locked_root":"/reports","can_change_path":false}"""
                                        .toResponseBody(json)
                                "/api/fs/stat" -> """{"path":"$path","stamp":"once","size":${fixture.length()} }""".toResponseBody(json)
                                "/api/fs/download" -> {
                                    downloads++
                                    response.header("Content-Disposition", "attachment; filename=\"${published.name}\"")
                                    fixture.source().buffer().asResponseBody(published.mime.toMediaType(), fixture.length())
                                }
                                else -> error("unexpected route")
                            }
                        response.body(body).build()
                    }.build()
            val client =
                ServerDeliveryClient(
                    "https://fixture.invalid/".toHttpUrl(),
                    http,
                    expand = { _, _, _, verify ->
                        verify()
                        ExpandedMessageResult.Loaded(tool)
                    },
                    permission = { bot, session -> grants.capture(bot, setOf(session)) },
                    versions = DeliveryVersions(store),
                )
            val exports = ReportExports(client, restored, privateCache)
            val managed = exports.prepareSave(preview, published, capture)
            assertEquals(0, downloads)
            var anonymous = false
            val pending =
                PendingDelivery(owner, managed, capture) { phase, count ->
                    if (phase == "下载" && count > 0L && !anonymous) {
                        assertTrue(privateCache.list().orEmpty().isEmpty())
                        anonymous = true
                    }
                }
            val destination = DownloadDestination(app, published.name, published.mime)
            val status = pending.saveVerified({ owner }, destination) { assertTrue(rows().single().pending) }
            assertTrue(anonymous)
            assertEquals(1, downloads)
            val saved = rows().single()
            assertFalse(saved.pending)
            assertEquals(uri(saved), destination.uri)
            assertTrue(status.endsWith(saved.name))
            val digest = checkNotNull(resolver.openInputStream(uri(saved))).fingerprint()
            assertEquals(fixture.inputStream().fingerprint(), digest)
            assertTrue(store.all.values.contains(digest))
            assertTrue(privateCache.list().orEmpty().isEmpty())
            val view = SavedDelivery(destination.uri, published.mime) { pending.allowed(owner) }
            val intent = requireNotNull(view.viewIntent())
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(uri(saved), intent.data)
            assertEquals(published.mime, intent.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
            if (format == ReportFormat.Pdf) {
                PdfRenderer(checkNotNull(resolver.openFileDescriptor(uri(saved), "r"))).use { pdf ->
                    assertTrue(pdf.pageCount > 0)
                    val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                    try {
                        for (page in setOf(0, pdf.pageCount - 1)) {
                            pdf.openPage(page).use { it.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            } else {
                assertTrue(checkNotNull(resolver.openInputStream(uri(saved))).matchesOffice(ext, 384 * 1024 * 1024) {})
            }
            grants.revoke(item.profile, item.sessionId)
            assertNull(view.viewIntent())
            assertEquals(digest, checkNotNull(resolver.openInputStream(uri(saved))).fingerprint())
        } finally {
            if (native == null) fixture.delete()
            privateCache.delete()
            app.deleteSharedPreferences("reports-$prefix")
        }
    }

    @LargeTest
    @Test
    fun exportedWordReopensFromDownloadsWithTheExactServerBytes() =
        runBlocking(Dispatchers.IO) {
            saveReport(ReportFormat.Word) { file ->
                ZipOutputStream(file.outputStream()).use { zip ->
                    zip.setLevel(0)

                    fun entry(
                        name: String,
                        content: String,
                    ) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(content.encodeToByteArray())
                        zip.closeEntry()
                    }
                    entry(
                        "[Content_Types].xml",
                        """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                           <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                           <Override PartName="/word/document.xml"
                           ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
                    )
                    entry(
                        "_rels/.rels",
                        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                           <Relationship Id="rId1" Target="word/document.xml"
                           Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"/></Relationships>""",
                    )
                    zip.putNextEntry(ZipEntry("word/document.xml"))
                    zip.write(
                        """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>"""
                            .encodeToByteArray(),
                    )
                    zip.write("<w:p><w:r><w:t>Test report</w:t></w:r></w:p>".encodeToByteArray())
                    val spaces = ByteArray(32768) { 32 }
                    repeat(MAX_COMPOSER_ATTACHMENT_BYTES / spaces.size + 2) { zip.write(spaces) }
                    zip.write("</w:body></w:document>".encodeToByteArray())
                    zip.closeEntry()
                }
            }
        }

    @LargeTest
    @Test
    fun exportedPdfReopensAndRendersFromDownloadsWithTheExactServerBytes() =
        runBlocking(Dispatchers.IO) {
            saveReport(ReportFormat.Pdf) { file ->
                file.outputStream().use { out ->
                    val offsets = mutableListOf<Long>()

                    fun line(text: String) = out.write("$text\n".encodeToByteArray())

                    fun obj(body: String) {
                        offsets.add(out.channel.position())
                        line("${offsets.size} 0 obj\n$body\nendobj")
                    }
                    line("%PDF-1.4")
                    obj("<< /Type /Catalog /Pages 2 0 R >>")
                    obj("<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>")
                    repeat(2) { obj("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Resources << >> /Contents 5 0 R >>") }
                    val draw = "10 10 60 60 re f"
                    obj("<< /Length ${draw.length} >>\nstream\n$draw\nendstream")
                    val padding = ByteArray(32768) { 32 }
                    repeat(MAX_COMPOSER_ATTACHMENT_BYTES / padding.size + 2) { out.write(padding) }
                    line("")
                    val xref = out.channel.position()
                    line("xref\n0 6\n0000000000 65535 f ")
                    for (offset in offsets) line(offset.toString().padStart(10, '0') + " 00000 n ")
                    line("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n$xref\n%%EOF")
                }
            }
        }

    private fun rows(): List<PendingDownloadRow> {
        val options =
            Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "owner_package_name=? AND relative_path=? AND _display_name LIKE ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(app.packageName, folder, "$prefix%"))
            }
        val columns =
            arrayOf(
                BaseColumns._ID,
                MediaColumns.GENERATION_ADDED,
                MediaColumns.OWNER_PACKAGE_NAME,
                MediaColumns.DISPLAY_NAME,
                MediaColumns.RELATIVE_PATH,
                MediaColumns.IS_PENDING,
            )
        val version = requireNotNull(MediaStore.getVersion(app, volume))
        return checkNotNull(resolver.query(collection, columns, options, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val row =
                        PendingDownloadRow(
                            cursor.getLong(0),
                            cursor.getLong(1),
                            cursor.getString(2),
                            cursor.getString(3),
                            cursor.getString(4),
                            cursor.getInt(5) == 1,
                            version,
                        )
                    check(row.name.startsWith(prefix) && row.owner == app.packageName && row.folder == folder)
                    add(row)
                }
            }
        }
    }

    @After
    fun cleanOnlyTheSyntheticRows() {
        for (item in rows()) {
            val selection = item.selection().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) }
            selection.putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "_id=? AND generation_added=? AND owner_package_name=? AND _display_name=? AND relative_path=?",
            )
            assertEquals(1, resolver.delete(uri(item), selection))
            prefs.edit().remove(item.id.toString()).commit()
        }
        assertTrue(rows().isEmpty())
    }

    private fun transfer(
        size: Long,
        allowed: () -> Boolean,
        onPin: (String) -> Unit,
        progress: (String, Long) -> Unit,
    ): PendingDelivery {
        val source =
            object : InputStream() {
                var remaining = size

                override fun read(): Int {
                    if (remaining == 0L) return -1
                    remaining--
                    return 'X'.code
                }

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (remaining == 0L) return -1
                    val count = minOf(remaining, len.toLong()).toInt()
                    b.fill('X'.code.toByte(), off, off + count)
                    remaining -= count
                    return count
                }
            }
        val plan =
            ManagedSave(
                app.cacheDir,
                size,
                name,
                mime,
                DeliveryLease(allowed),
                recheck = {},
                fetch = { it(source) },
                pin = onPin,
            )
        return PendingDelivery(owner, plan, allowed, progress)
    }

    @LargeTest
    @Test
    fun formerBoundaryPlusOneStaysHiddenThroughReadbackThenReopensWithTheSameDigest() =
        runBlocking(Dispatchers.IO) {
            val size = 256L * 1024 * 1024 + 1
            assertTrue("Need space for stage and destination", app.cacheDir.usableSpace > 2 * size + MANAGED_SPACE_RESERVE)
            var digest = ""
            var observed = false
            var verified = false
            val file =
                transfer(size, { true }, { digest = it }) { phase, bytes ->
                    if (phase == "写入" && bytes > 0 && !observed) {
                        assertTrue(rows().single().pending)
                        PendingDownloads(app).recover()
                        assertTrue(rows().single().pending)
                        observed = true
                    }
                }
            val result =
                file.saveVerified({ owner }, DownloadDestination(app, name, mime)) {
                    assertTrue(rows().single().pending)
                    verified = true
                }
            assertTrue(observed && verified)
            val saved = rows().single()
            assertFalse(saved.pending)
            assertTrue(result.endsWith(saved.name))
            assertFalse(prefs.contains(saved.id.toString()))
            val check = MessageDigest.getInstance("SHA-256")
            var count = 0L
            checkNotNull(resolver.openInputStream(uri(saved))).use { input ->
                val block = ByteArray(32768)
                while (true) {
                    val read = input.read(block)
                    if (read < 0) break
                    check.update(block, 0, read)
                    count += read
                }
            }
            assertEquals(size, count)
            assertEquals("97176bdc189cd0d9546be75102ce6cf0d32349224b4fee009a8eb9cb78bbdefe", digest)
            assertEquals(digest, check.digest().toByteString().hex())
        }

    @Test
    fun pagedTextReceiptsRequireExactNativeBytesBeforePublishing() =
        runBlocking(Dispatchers.IO) {
            val call = "write"
            val raw = "a\nb\n"
            val proof = HistoryWriteProof.compute(3L, raw)
            val earlier = SessionMessage("assistant", "", serverId = 3L, writeCalls = mapOf(call to proof))
            val variants = listOf(raw, "a\r\nb\r\n", "\ufeffa\nb\n", "\ufeffa\r\nb\r\n")
            for ((index, text) in variants.withIndex()) {
                val bytes = text.encodeToByteArray()
                val name = "$prefix-$index.txt"
                val path = "/reports/$name"
                val later =
                    SessionMessage(
                        "tool",
                        """{"resolved_path":"$path","bytes_written":${bytes.size},"files_modified":["$path"]}""",
                        toolCallId = call,
                        toolName = "write_file",
                        serverId = 4L,
                    )
                val page = mapHistory(listOf(later))
                val part =
                    page
                        .bindEarlierTools(listOf(earlier), 4L)
                        .single()
                        .parts
                        .single() as Part.Tool
                assertEquals(proof, part.writeProof)
                val item = requireNotNull(ServerDelivery.from(part)?.artifact("rose", "s1", "report", 1L))
                val pins = mutableMapOf<String, String>()
                val versions =
                    DeliveryVersions(pins::get) { key, value ->
                        pins[key] = value
                        true
                    }
                val lease = DeliveryLease { true }

                suspend fun save(data: ByteArray) {
                    val plan =
                        ManagedSave(
                            app.cacheDir,
                            data.size.toLong(),
                            name,
                            mime,
                            lease,
                            recheck = {},
                            fetch = { it(data.inputStream()) },
                            pin = { versions.verifyDigest(item, "source", it, lease) },
                        )
                    val pending = PendingDelivery(owner, plan, { true }) { _, _ -> }
                    pending.saveVerified({ owner }, DownloadDestination(app, name, mime))
                }
                val changed = text.replace('a', 'x').encodeToByteArray()
                assertTrue(runCatching { save(changed) }.exceptionOrNull() is ApiException)
                assertFalse(rows().any { it.name == name })
                assertTrue(pins.isEmpty())
                save(bytes)
                val published = rows().single { it.name == name }
                assertFalse(published.pending)
                assertArrayEquals(bytes, checkNotNull(resolver.openInputStream(uri(published))).use { it.readBytes() })
            }
        }

    @Test
    fun revocationAt65536BytesRemovesOnlyOurUnpublishedDownload() =
        runBlocking(Dispatchers.IO) {
            var allowed = true
            val payload = "prior".encodeToByteArray()
            PendingDelivery(owner, payload, { true }, null).saveVerified({ owner }, DownloadDestination(app, name, mime))
            val original = rows().single()
            val file =
                transfer(7L * 1024 * 1024, { allowed }, {}) { phase, bytes ->
                    if (phase == "写入" && bytes == 65536L) {
                        assertEquals(1, rows().count { it.pending })
                        allowed = false
                    }
                }
            assertTrue(runCatching { file.saveVerified({ owner }, DownloadDestination(app, name, mime)) }.isFailure)
            assertFalse(allowed)
            assertEquals(original, rows().single())
            assertArrayEquals(payload, checkNotNull(resolver.openInputStream(uri(original))).use { it.readBytes() })
        }

    @Test
    fun sameNameIsNeverAReplacementAndStaleJournalCannotDeletePublishedBytes() =
        runBlocking(Dispatchers.IO) {
            val first = "first".encodeToByteArray()
            val next = "other".encodeToByteArray()
            for (payload in listOf(first, next)) {
                PendingDelivery(owner, payload, { true }, null).saveVerified({ owner }, DownloadDestination(app, name, mime))
            }
            val saved = rows().sortedBy { it.generation }
            assertEquals(2, saved.size)
            assertEquals(2, saved.map { it.name }.distinct().size)
            for (item in saved) {
                assertFalse(item.pending)
                assertTrue(prefs.edit().putString(item.id.toString(), item.fingerprint()).commit())
            }
            PendingDownloads(app).recover()
            assertEquals(saved.toSet(), rows().toSet())
            val texts = saved.map { checkNotNull(resolver.openInputStream(uri(it))).use { input -> input.readBytes().decodeToString() } }
            assertEquals(setOf("first", "other"), texts.toSet())
        }

    @Test
    fun freshRegistryRemovesAnAbandonedPendingRowOnlyWithItsExactGeneration() {
        val initial =
            ContentValues().apply {
                put(MediaColumns.DISPLAY_NAME, name)
                put(MediaColumns.RELATIVE_PATH, folder)
                put(MediaColumns.MIME_TYPE, mime)
                put(MediaColumns.IS_PENDING, 1)
            }
        val inserted = checkNotNull(resolver.insert(collection, initial))
        val row = rows().single()
        assertEquals(uri(row), inserted)
        assertTrue(row.pending)
        val key = row.id.toString()
        assertTrue(prefs.edit().putString(key, row.copy(generation = row.generation + 1).fingerprint()).commit())
        PendingDownloads(app).recover()
        assertEquals(row, rows().single())
        assertTrue(prefs.edit().putString(key, row.fingerprint()).commit())
        PendingDownloads(app).recover()
        assertTrue(rows().isEmpty())
        assertFalse(prefs.contains(key))
    }

    @Test
    fun heldDescriptorCanRewindItsOwnPrefixButCannotEraseAnotherWritersDataOrANonemptyOriginal() {
        val block = ByteArray(32768) { 65 }
        val prefixDigest = MessageDigest.getInstance("SHA-256").apply { update(block) }.digest(block)
        for (mode in listOf("ordinary", "swapped", "moved", "existing")) {
            val file = File.createTempFile("delivery-", ".txt", app.cacheDir)
            try {
                if (mode == "existing") file.writeBytes(block)
                val output = DeliveryDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE))
                if (mode == "existing") {
                    assertTrue(runCatching { output.initialize() }.isFailure)
                    output.abort(0L, ByteArray(0)) { true }
                    assertArrayEquals(block, file.readBytes())
                    continue
                }
                output.initialize()
                repeat(2) { assertEquals(block.size, output.write(block, 0, block.size)) }
                if (mode == "swapped") file.writeBytes(ByteArray(65536) { 66 })
                output.abort(65536L, prefixDigest) { held ->
                    mode != "moved" &&
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                            phoneFileVersion(it.fileDescriptor)?.sameFile(held) == true
                        }
                }
                when (mode) {
                    "ordinary" -> assertEquals(0L, file.length())
                    "swapped" -> assertArrayEquals(ByteArray(65536) { 66 }, file.readBytes())
                    else -> assertEquals(65536L, file.length())
                }
            } finally {
                file.delete()
            }
        }
    }
}
