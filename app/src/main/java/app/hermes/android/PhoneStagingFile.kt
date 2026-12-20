package app.hermes.android

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor

/** A path-backed provider can recycle a document URI. Keep the original inode alive through
 * cleanup, and require both that identity and the exact bytes we finished writing. */
internal class PhoneStagingFile(
    private val resolver: ContentResolver,
    private val created: Uri,
) {
    private var retained: ParcelFileDescriptor? = null
    private var expected: StageVersion? = null
    private var written = 0

    fun write(
        contents: ByteArray,
        guard: () -> Unit,
    ) {
        checkNotNull(resolver.openAssetFileDescriptor(created, "wt")).use { document ->
            val fd = document.fileDescriptor
            if (document.startOffset == 0L) {
                expected = version(fd)?.takeIf { it.size == 0L }
                if (expected != null) retained = runCatching { ParcelFileDescriptor.dup(fd) }.getOrNull()
            }
            document.createOutputStream().use { stream ->
                while (written < contents.size) {
                    guard()
                    val size = minOf(32 * 1024, contents.size - written)
                    stream.write(contents, written, size)
                    written += size
                    if (expected != null) expected = version(fd)
                }
            }
        }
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
        val current = resolver.openFileDescriptor(uri, "r") ?: return false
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
