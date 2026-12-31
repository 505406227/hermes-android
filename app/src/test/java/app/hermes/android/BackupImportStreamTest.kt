package app.hermes.android

import android.content.Context
import androidx.compose.runtime.MutableState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

private class ObservedInput(
    source: InputStream,
    private val failure: Throwable? = null,
) : FilterInputStream(source) {
    var consumed = 0L
    var closed = 0

    override fun read(
        buffer: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        if (consumed > 0 && failure != null) throw failure
        return super.read(buffer, off, len).also { if (it > 0) consumed += it }
    }

    override fun close() {
        closed++
        super.close()
    }
}

private class ImportSession {
    val target = BackupImportTarget("https://test.invalid", "rose", "changed") { true }
    var uploads = 0
    var uploaded: ByteArray? = null
    var exhaustedDuringRead = false

    suspend fun importOnce(
        input: InputStream,
        limit: Long = MAX_BACKUP_IMPORT_BYTES,
    ) {
        val ticket = checkNotNull(target.begin())
        try {
            target.restore(
                ticket,
                read = {
                    try {
                        "backup.zip" to readDocumentBytesBounded(input, limit)
                    } catch (oom: OutOfMemoryError) {
                        exhaustedDuringRead = true
                        throw oom
                    }
                },
                upload = { name, bytes, guard ->
                    guard.verify()
                    uploads++
                    uploaded = bytes
                    SpawnedActionReceipt(true, null, "import", archive = name)
                },
            )
        } finally {
            target.finish(ticket)
        }
    }
}

class BackupImportStreamTest {
    @get:Rule val files = TemporaryFolder.builder().assureDeletion().build()

    @Test fun exactLimitSucceedsAndOneByteOverClosesWithoutUploading() =
        runBlocking {
            val session = ImportSession()
            val bytes = ByteArray(16 * 1024 + 1) { it.toByte() }
            val rejected = ObservedInput(bytes.inputStream())
            val failure = runCatching { session.importOnce(rejected, bytes.size - 1L) }.exceptionOrNull()
            assertTrue(failure is BackupImportReadFailure && failure.sizeOrMemory)
            assertEquals(1, rejected.closed)
            assertEquals(0, session.uploads)
            assertNull(session.target.selection)

            val accepted = ObservedInput(bytes.inputStream())
            session.importOnce(accepted, bytes.size.toLong())
            assertEquals(1, accepted.closed)
            assertEquals(1, session.uploads)
            assertArrayEquals(bytes, session.uploaded)
        }

    @Test fun providerFailureIsSanitizedButCancellationAndSeriousErrorsEscapeAfterClosing() =
        runBlocking {
            val session = ImportSession()
            for (cause in listOf(IOException("private provider path"), CancellationException("stop"), LinkageError("bad provider"))) {
                val input = ObservedInput(byteArrayOf(80, 75).inputStream(), cause)
                val failure = runCatching { session.importOnce(input) }.exceptionOrNull()
                if (cause is IOException) {
                    assertTrue(failure is BackupImportReadFailure && !failure.sizeOrMemory)
                    assertNull(failure?.message)
                    assertNull(failure?.cause)
                } else {
                    assertSame(cause, failure)
                }
                assertEquals(2L, input.consumed)
                assertEquals(1, input.closed)
                assertEquals(0, session.uploads)
                assertNull(session.target.selection)
            }
        }

    @Test fun largeFileExhaustsOnlyTheChildHeapAndANewSelectionCanSucceed() {
        val archive = files.newFile("48 MiB.zip")
        RandomAccessFile(archive, "rw").use { it.setLength(48L * 1024 * 1024) }
        val log = files.newFile("child.log")
        // The Gradle worker's java.class.path may contain only its bootstrap jar.
        val classes =
            listOf(
                BackupImportSmallHeap::class.java,
                BackupImportTarget::class.java,
                Unit::class.java,
                CoroutineScope::class.java,
                MutableState::class.java,
                Context::class.java,
            )
        val classpath =
            classes
                .map {
                    File(
                        it.protectionDomain.codeSource.location
                            .toURI(),
                    )
                }.distinct()
                .joinToString(File.pathSeparator)
        val java = File(System.getProperty("java.home"), if (File.separatorChar == '\\') "bin/java.exe" else "bin/java")
        val child =
            ProcessBuilder(
                java.absolutePath,
                "-Xmx48m",
                "-XX:ActiveProcessorCount=1",
                "-XX:-HeapDumpOnOutOfMemoryError",
                "-Djava.io.tmpdir=${files.root.absolutePath}",
                "-cp",
                classpath,
                BackupImportSmallHeap::class.java.name,
                archive.absolutePath,
            ).directory(files.root).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue("Timed out reading the backup", child.waitFor(30, TimeUnit.SECONDS))
            val output = log.readText()
            assertEquals(output, 0, child.exitValue())
            assertTrue(output, "retry succeeded" in output)
        } finally {
            if (child.isAlive) check(child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)) { "Child still running" }
        }
    }
}

internal object BackupImportSmallHeap {
    @JvmStatic
    fun main(args: Array<String>) {
        val file = File(args.single())
        check(Runtime.getRuntime().maxMemory() <= file.length() && file.length() < MAX_BACKUP_IMPORT_BYTES)
        runBlocking {
            val session = ImportSession()
            val stream = file.inputStream()
            val input = ObservedInput(stream)
            val failure = runCatching { session.importOnce(input) }.exceptionOrNull()
            check(session.exhaustedDuringRead && failure is BackupImportReadFailure && failure.sizeOrMemory)
            check(input.consumed > 0L && input.closed == 1 && !stream.channel.isOpen)
            check(session.uploads == 0 && session.target.selection == null)

            val small = byteArrayOf(80, 75, 3, 4)
            file.writeBytes(small)
            val retry = ObservedInput(file.inputStream())
            session.importOnce(retry)
            check(retry.closed == 1 && session.uploads == 1 && small.contentEquals(session.uploaded))
            println("retry succeeded")
        }
    }
}
