package app.hermes.android

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest

private const val SELECT_NEW = "请选择一个新的空文件，或使用保存到下载"

/** The descriptor is retained until the whole source has finished copying.
 * Only a regular single-link file that was empty when opened can be rewound. */
internal class DeliveryDescriptor(
    private val file: ParcelFileDescriptor,
    private val appendOnly: Boolean = false,
) {
    private val fd = file.fileDescriptor
    private var previous: StageVersion? = null
    private var position = 0L
    private var ready = false
    private var closed = false

    fun initialize() {
        val mode = Os.fstat(fd).st_mode
        if (OsConstants.S_ISREG(mode)) {
            val initial = phoneFileVersion(fd)
            if (initial == null || initial.size != 0L) throw ApiException(SELECT_NEW)
            if (!appendOnly && Os.pread(fd, ByteArray(1), 0, 1, 0L) != 0) throw ApiException(SELECT_NEW)
            previous = initial
        } else if (!appendOnly || !OsConstants.S_ISFIFO(mode)) {
            throw ApiException(SELECT_NEW)
        }
        ready = true
    }

    fun write(
        block: ByteArray,
        from: Int,
        length: Int,
    ): Int {
        check(ready && !closed)
        val before = previous
        if (before != null) {
            val current = phoneFileVersion(fd) ?: throw ApiException(SELECT_NEW)
            if (!before.sameFile(current) || current.size != position) throw ApiException(SELECT_NEW)
        }
        val count =
            if (appendOnly) {
                Os.write(fd, block, from, minOf(length, 4096))
            } else {
                Os.pwrite(fd, block, from, length, position)
            }
        if (count !in 1..length) throw ApiException("保存位置未接收文件")
        position += count
        if (before != null) {
            val after = phoneFileVersion(fd) ?: throw ApiException(SELECT_NEW)
            if (!before.sameFile(after) || after.size != position) throw ApiException(SELECT_NEW)
            previous = after
        }
        return count
    }

    fun finish() {
        check(ready && !closed)
        if (previous != null) Os.fsync(fd)
        closed = true
        file.close()
    }

    /** A path may have been recycled, moved, linked or replaced while the
     * provider was busy. Never reopen a URI for mutation or delete a document. */
    private fun rewind(
        length: Long,
        expected: ByteArray,
        stillNamed: (StageVersion) -> Boolean,
    ) {
        val last = previous ?: return
        if (appendOnly || !ready || length <= 0 || length != position || last.size != length) return
        val current = phoneFileVersion(fd) ?: return
        if (last != current && !last.metadataAdvanced(current)) return
        if (!stillNamed(current)) return
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(32 * 1024)
        var read = 0L
        while (read < length) {
            val requested = minOf(block.size.toLong(), length - read).toInt()
            val count = Os.pread(fd, block, 0, requested, read)
            if (count !in 1..requested) return
            digest.update(block, 0, count)
            read += count
        }
        if (!MessageDigest.isEqual(digest.digest(), expected)) return
        if (!stillNamed(current) || phoneFileVersion(fd) != current) return
        Os.ftruncate(fd, 0L)
        Os.fsync(fd)
    }

    fun abort(
        length: Long,
        digest: ByteArray,
        stillNamed: (StageVersion) -> Boolean,
    ) {
        if (closed) return
        closed = true
        try {
            rewind(length, digest, stillNamed)
        } finally {
            file.closeWithError("Delivery interrupted")
        }
    }
}

internal abstract class DescriptorDestination(
    context: Context,
) : DeliveryDestination {
    protected val resolver = context.applicationContext.contentResolver
    protected abstract val uri: Uri
    private var output: DeliveryDescriptor? = null

    protected fun start(
        file: ParcelFileDescriptor,
        appendOnly: Boolean = false,
    ) {
        val descriptor = DeliveryDescriptor(file, appendOnly)
        output = descriptor
        descriptor.initialize()
    }

    override fun write(
        block: ByteArray,
        from: Int,
        length: Int,
    ): Int = checkNotNull(output).write(block, from, length)

    override fun closeForRead() = checkNotNull(output).finish()

    override fun read(): InputStream = ParcelFileDescriptor.AutoCloseInputStream(checkNotNull(resolver.openFileDescriptor(uri, "r")))

    protected open fun stillNamed(held: StageVersion): Boolean = false

    override fun abort(
        length: Long,
        digest: ByteArray,
    ) {
        output?.abort(length, digest, ::stillNamed)
    }
}

/** ACTION_CREATE_DOCUMENT grants one new document. Never request a tree,
 * a persistable grant or a truncating reopen of an arbitrary returned URI. */
internal class PickedDocument(
    private val context: Context,
    override val uri: Uri,
) : DescriptorDestination(context) {
    var openedWritableDescriptor: Boolean = false
        private set

    private fun size(): Long? =
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { rows ->
            if (!rows.moveToFirst() || rows.isNull(0)) return@use null
            rows.getLong(0)
        }

    override fun open(verify: () -> Unit) {
        if (!DocumentsContract.isDocumentUri(context, uri)) throw ApiException(SELECT_NEW)
        verify()
        if (size()?.let { it != 0L } == true) throw ApiException(SELECT_NEW)
        verify()
        val file =
            try {
                resolver.openFileDescriptor(uri, "rw")
            } catch (_: FileNotFoundException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        if (file != null) {
            openedWritableDescriptor = true
            start(file)
        } else {
            // A stream-only provider must explicitly confirm an empty target.
            // Append mode avoids the unspecified truncation behavior of "w".
            verify()
            if (size() != 0L) throw ApiException(SELECT_NEW)
            verify()
            val streamFile = checkNotNull(resolver.openFileDescriptor(uri, "wa"))
            openedWritableDescriptor = true
            start(streamFile, appendOnly = true)
        }
    }

    override fun stillNamed(held: StageVersion): Boolean =
        resolver.openFileDescriptor(uri, "r")?.use { current ->
            val named = phoneFileVersion(current.fileDescriptor) ?: return@use false
            named.size == held.size &&
                (named.sameFile(held) || uri.isSystemDocument() && named.inode == held.inode)
        } == true

    override fun publish(verify: () -> Unit): String {
        verify()
        return "文件已保存"
    }
}
