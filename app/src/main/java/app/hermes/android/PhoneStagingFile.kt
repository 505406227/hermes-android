package app.hermes.android

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor

/** Keep the empty document open until installation or cleanup. A path-backed provider can
 * reuse its URI for another file even between two calls in the same save operation. */
internal class PhoneStagingFile(
    private val created: Uri,
    private val openDescriptor: (Uri, String) -> ParcelFileDescriptor?,
) {
    private var retained: ParcelFileDescriptor? = null
    private var expected: StageVersion? = null
    private var written = 0

    fun write(
        contents: ByteArray,
        guard: () -> Unit,
    ) {
        check(retained == null)
        guard()
        val reader = open("r")
        retained = reader
        val original = reader.fileDescriptor
        val empty = version(original) ?: changed()
        if (empty.size != 0L || Os.pread(original, ByteArray(1), 0, 1, 0L) != 0 || version(original) != empty) changed()
        expected = empty
        verify(guard)
        // A truncating open could destroy a replacement before we ever compare its identity.
        // Providers without a seekable, non-truncating descriptor cannot safely save this way.
        guard()
        open("rw").use { document ->
            val writer = document.fileDescriptor
            while (written < contents.size) {
                val before = verify(guard, writer)
                val size = minOf(32 * 1024, contents.size - written)
                val count = Os.pwrite(writer, contents, written, size, written.toLong())
                if (count !in 1..size) changed()
                written += count
                val after = version(writer) ?: changed()
                if (!before.sameFile(after) || after.size != written.toLong() || version(original) != after) changed()
                expected = after
            }
            verify(guard, writer)
        }
    }

    private fun open(mode: String): ParcelFileDescriptor =
        try {
            openDescriptor(created, mode) ?: changed()
        } catch (failure: Exception) {
            expected = null
            throw failure
        }

    private fun changed(): Nothing {
        expected = null
        throw FolderProblem("无法核实临时文件，已停止保存", "The temporary document changed or could not be verified")
    }

    fun verify(guard: () -> Unit) {
        verify(guard, null)
    }

    private fun verify(
        guard: () -> Unit,
        writer: FileDescriptor?,
    ): StageVersion {
        guard()
        val previous = expected ?: changed()
        val original = retained?.fileDescriptor ?: changed()
        open("r").use { current ->
            guard()
            if (version(current.fileDescriptor) != previous || version(original) != previous) changed()
            if (writer != null && version(writer) != previous) changed()
        }
        guard()
        if (version(original) != previous || previous.size != written.toLong()) changed()
        return previous
    }

    fun close() {
        runCatching { retained?.close() }
        retained = null
    }

    /** Called only for this operation's random temporary name while its original grant is held.
     * A provider that exposes only a stream, an ambiguous write, or a changed file is left alone. */
    fun matches(
        uri: Uri,
        size: Long,
        bytes: ByteArray,
    ): Boolean {
        val original = retained?.fileDescriptor ?: return false
        val before = expected ?: return false
        if (uri != created || size != written.toLong() || before.size != size || version(original) != before) return false
        val current = openDescriptor(uri, "r") ?: return false
        return ParcelFileDescriptor.AutoCloseInputStream(current).use { input ->
            if (version(current.fileDescriptor) != before) return@use false
            val content = input.readNBytes(written + 1)
            before.ownsPrefix(version(current.fileDescriptor), written, bytes, content) && version(original) == before
        }
    }

    fun unchanged(): Boolean {
        val descriptor = retained?.fileDescriptor ?: return false
        return expected != null && version(descriptor) == expected
    }

    private fun version(fd: FileDescriptor): StageVersion? =
        runCatching {
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_ino <= 0L) return null
            StageVersion(stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
        }.getOrNull()
}

internal data class StageVersion(
    val device: Long,
    val inode: Long,
    val size: Long,
    val changed: Long,
    val nanos: Long,
) {
    fun sameFile(other: StageVersion): Boolean = device == other.device && inode == other.inode

    fun ownsPrefix(
        current: StageVersion?,
        written: Int,
        planned: ByteArray,
        content: ByteArray,
    ): Boolean =
        current == this &&
            size == written.toLong() &&
            written in 0..planned.size &&
            content.size == written &&
            content.indices.all { content[it] == planned[it] }
}
