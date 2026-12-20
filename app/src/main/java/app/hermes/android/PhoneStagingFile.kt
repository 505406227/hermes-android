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
            guard()
            val writer = document.fileDescriptor
            val systemStorage = created.scheme == "content" && created.authority == "com.android.externalstorage.documents"
            val binding = StageWriteBinding.bind(empty, version(writer), systemStorage) ?: changed()
            if (Os.pread(writer, ByteArray(1), 0, 1, 0L) != 0) changed()
            val block = ByteArray(minOf(32 * 1024, contents.size))

            fun checkWriter(readerVersion: StageVersion) {
                if (!binding.matches(readerVersion, version(writer))) changed()
            }

            while (written < contents.size) {
                val before = checkedReader(guard)
                checkWriter(before)
                val start = written
                val size = minOf(block.size, contents.size - start)
                val count = Os.pwrite(writer, contents, start, size, start.toLong())
                if (count !in 1..size) changed()
                written += count
                // The write mount can cache its timestamps. Only the retained read descriptor
                // supplies the next version for reopening the URI, installation and cleanup.
                val after = version(original) ?: changed()
                if (!before.sameFile(after) || after.size != written.toLong()) changed()
                checkWriter(after)
                expected = after
                guard()
                if (version(original) != after || Os.pread(original, block, 0, count, start.toLong()) != count) changed()
                if ((0 until count).any { block[it] != contents[start + it] } || version(original) != after) changed()
            }
            checkWriter(checkedReader(guard))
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
        checkedReader(guard)
    }

    private fun checkedReader(guard: () -> Unit): StageVersion {
        guard()
        val previous = expected ?: changed()
        val original = retained?.fileDescriptor ?: changed()
        open("r").use { current ->
            guard()
            if (version(current.fileDescriptor) != previous || version(original) != previous) changed()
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
            StageVersion(
                stat.st_dev,
                stat.st_ino,
                stat.st_size,
                stat.st_ctim.tv_sec,
                stat.st_ctim.tv_nsec,
                stat.st_mtim.tv_sec,
                stat.st_mtim.tv_nsec,
            )
        }.getOrNull()
}

/** ExternalStorageProvider may return a lower filesystem reader and a FUSE writer for
 * the same document. Pin each to its own mount. Never relax reader-to-reader comparisons. */
internal class StageWriteBinding private constructor(
    private val reader: StageVersion,
    private val writer: StageVersion,
) {
    fun matches(
        read: StageVersion,
        write: StageVersion?,
    ): Boolean {
        if (write == null || !reader.sameFile(read) || !writer.sameFile(write)) return false
        return if (reader.device == writer.device) read == write else read.size == write.size
    }

    companion object {
        fun bind(
            read: StageVersion,
            write: StageVersion?,
            systemStorage: Boolean,
        ): StageWriteBinding? {
            if (write == null || read.size != 0L || write.size != 0L || read.inode != write.inode) return null
            if (read.device == write.device) {
                if (read != write) return null
            } else if (!systemStorage || read.modified != write.modified || read.modifiedNanos != write.modifiedNanos) {
                return null
            }
            return StageWriteBinding(read, write)
        }
    }
}

internal data class StageVersion(
    val device: Long,
    val inode: Long,
    val size: Long,
    val changed: Long,
    val nanos: Long,
    val modified: Long,
    val modifiedNanos: Long,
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
