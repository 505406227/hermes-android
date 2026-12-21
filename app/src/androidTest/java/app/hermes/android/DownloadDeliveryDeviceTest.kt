package app.hermes.android

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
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
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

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
