package app.hermes.android

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.util.Arrays

private const val STAGE_BLOCK_SIZE = 32 * 1024
private const val STAGE_VERIFY_SIZE = 512 * 1024

internal fun Uri.isSystemDocument(): Boolean = scheme == "content" && authority == "com.android.externalstorage.documents"

/** Each append is one system call on the pinned temporary document. After a verified
 * publication, grow the middle writes to bound the cost of proving the entire prefix
 * again on every reopen. Keep the first and last writes small. Never retry a short
 * write here: the caller must verify the bytes and renew its checks before continuing. */
internal fun appendStageBlock(
    length: Int,
    written: Int,
    republished: Boolean,
    write: (Int) -> Int,
): Int {
    require(written in 0 until length)
    val remaining = length - written
    val requested =
        when {
            written < STAGE_BLOCK_SIZE -> minOf(remaining, STAGE_BLOCK_SIZE - written)
            !republished || remaining <= 2 * STAGE_BLOCK_SIZE -> minOf(remaining, STAGE_BLOCK_SIZE)
            else -> minOf(written, STAGE_VERIFY_SIZE, remaining - STAGE_BLOCK_SIZE)
        }
    val count = write(requested)
    return if (count in 1..requested) count else 0
}

/** Keep the empty document open until installation or cleanup. A path-backed provider can
 * reuse its URI for another file even between two calls in the same save operation. */
internal class PhoneStagingFile(
    private val created: Uri,
    private val openDescriptor: (Uri, String) -> ParcelFileDescriptor?,
    private val checkLocation: () -> Unit,
) {
    constructor(
        created: Uri,
        openDescriptor: (Uri, String) -> ParcelFileDescriptor?,
    ) : this(created, openDescriptor, {})

    private var retained: ParcelFileDescriptor? = null
    private var expected: StageVersion? = null
    private var cleanupVersion: StageVersion? = null
    private var cleanupRechecked = false
    private var written = 0
    private var republished = false
    private var splitMountContents: ByteArray? = null
    private var block = ByteArray(STAGE_BLOCK_SIZE)
    private val systemStorage = created.isSystemDocument()

    fun write(
        contents: ByteArray,
        guard: () -> Unit,
    ) {
        check(retained == null)
        guard()
        val reader = open("r")
        retained = reader
        val original = reader.fileDescriptor
        val empty = phoneFileVersion(original) ?: changed()
        if (empty.size != 0L || !atEnd(original)) changed()
        expected = empty
        val prepared = checkedReader(guard)
        if (contents.isEmpty()) return
        // A truncating open could destroy a replacement before we ever compare its identity.
        // Providers without a seekable, non-truncating descriptor cannot safely save this way.
        guard()
        open("rw").use { document ->
            guard()
            val writer = document.fileDescriptor
            val binding = StageWriteBinding.bind(prepared, phoneFileVersion(writer), systemStorage) ?: changed()
            if (!atEnd(writer)) changed()
            if (binding.splitMount) {
                splitMountContents = contents
                if (contents.size > block.size) block = ByteArray(minOf(contents.size, STAGE_VERIFY_SIZE))
            }

            fun checkWriter(readerVersion: StageVersion) {
                if (!binding.matches(readerVersion, phoneFileVersion(writer))) changed()
            }

            while (written < contents.size) {
                val before = checkedReader(guard)
                checkWriter(before)
                val start = written
                val count =
                    appendStageBlock(contents.size, start, republished) { requested ->
                        Os.pwrite(writer, contents, start, requested, start.toLong())
                    }
                if (count == 0) changed()
                written += count
                // The write mount can cache its timestamps. Only the retained read descriptor
                // supplies the next version for reopening the URI, installation and cleanup.
                val after = phoneFileVersion(original) ?: changed()
                if (!before.sameFile(after) || after.size != written.toLong()) changed()
                checkWriter(after)
                expected = after
                guard()
                expected = confirmed(original, guard) ?: changed()
                guard()
                if (!readMatches(original, contents, start, count, guard, STAGE_BLOCK_SIZE)) changed()
                expected = confirmed(original, guard) ?: changed()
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
        cleanupVersion = null
        throw FolderProblem("无法核实临时文件，已停止保存", "The temporary document changed or could not be verified")
    }

    private fun atEnd(fd: FileDescriptor): Boolean = Os.pread(fd, ByteArray(1), 0, 1, 0L) == 0

    fun verify(guard: () -> Unit): StageVersion = checkedReader(guard)

    private fun checkedReader(guard: () -> Unit): StageVersion {
        val original = retained?.fileDescriptor ?: changed()
        repeat(2) {
            guard()
            val current =
                open("r").use { document ->
                    guard()
                    val fd = document.fileDescriptor
                    if (written == 0 && systemStorage) {
                        expected?.verifyEmpty({ phoneFileVersion(fd) }) { atEnd(fd) } ?: changed()
                    } else {
                        confirmed(fd, guard) ?: changed()
                    }
                }
            // Both open descriptors can follow a move outside the selected folder.
            // Resolve the name again after all callbacks and long prefix scans.
            guard()
            // Android's ExternalStorageProvider resolves a path on each open.
            // Providers with opaque IDs also need a fresh directory membership check.
            if (!systemStorage) checkLocation()
            val status = current.pathStatus(::atPath, { phoneFileVersion(original) }, guard)
            when (status) {
                StagePathStatus.Current -> {
                    expected = current
                    return current
                }
                StagePathStatus.Recheck -> {
                    if (splitMountContents == null && !(systemStorage && written == 0)) changed()
                    expected = current
                }
                StagePathStatus.Lost -> changed()
            }
        }
        changed()
    }

    private fun atPath(): StageVersion? = open("r").use { phoneFileVersion(it.fileDescriptor) }

    private fun readMatches(
        fd: FileDescriptor,
        data: ByteArray,
        start: Int,
        count: Int,
        guard: () -> Unit,
        readLimit: Int = STAGE_VERIFY_SIZE,
    ): Boolean {
        var offset = 0
        while (offset < count) {
            if (offset > 0) guard()
            val read = Os.pread(fd, block, offset, minOf(count - offset, readLimit), (start + offset).toLong())
            if (read <= 0) return false
            offset += read
        }
        return Arrays.equals(block, 0, count, data, start, start + count)
    }

    /** Reopening a document after a FUSE write can update ctime on the backing inode.
     * Attest the entire prefix again, including when a lock interrupted the last block. */
    private fun confirmed(
        fd: FileDescriptor,
        guard: () -> Unit,
    ): StageVersion? {
        val before = expected ?: return null
        val verified =
            before.verifyReader(written, splitMountContents, { phoneFileVersion(fd) }) { contents, offset, count ->
                guard()
                readMatches(fd, contents, offset, count, guard)
            } ?: return null
        if (verified != before) republished = true
        return verified
    }

    fun close() {
        runCatching { retained?.close() }
        retained = null
        splitMountContents = null
    }

    /** Called only for this operation's random temporary name while its original grant is held.
     * A provider that exposes only a stream, an ambiguous write, or a changed file is left alone. */
    fun matches(
        uri: Uri,
        size: Long,
        bytes: ByteArray,
    ): Boolean {
        cleanupVersion = null
        val original = retained?.fileDescriptor ?: return false
        if (uri != created || size != written.toLong() || confirmed(original) {} == null) return false
        val current = openDescriptor(uri, "r") ?: return false
        cleanupVersion =
            ParcelFileDescriptor.AutoCloseInputStream(current).use { input ->
                if (confirmed(current.fileDescriptor) {} == null) return false
                val content = input.readNBytes(written + 1)
                val after = confirmed(current.fileDescriptor) {} ?: return false
                if (!after.ownsPrefix(phoneFileVersion(current.fileDescriptor), written, bytes, content)) return false
                after
            }
        return unchanged()
    }

    fun unchanged(): Boolean {
        val verified = cleanupVersion ?: return false
        val descriptor = retained?.fileDescriptor ?: return false
        cleanupVersion =
            runCatching {
                verified.cleanupProof(::atPath, { phoneFileVersion(descriptor) }) {
                    recheckCleanup(verified)
                }
            }.getOrNull()
        return cleanupVersion != null
    }

    // A last metadata publication can arrive after the writer is closed on
    // interruption. Only reopen this same random temporary name, never the
    // destination. This is local evidence for cleanup, not a new tool grant.
    private fun recheckCleanup(verified: StageVersion): StageVersion? {
        val planned = splitMountContents ?: return null
        if (cleanupRechecked || written == 0) return null
        cleanupRechecked = true
        return open("r").use { document ->
            val fd = document.fileDescriptor
            verified.verifyReader(written, planned, { phoneFileVersion(fd) }) { data, offset, count ->
                readMatches(fd, data, offset, count, {})
            }
        }
    }
}

internal fun phoneFileVersion(fd: FileDescriptor): StageVersion? =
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

internal enum class StagePathStatus {
    Current,
    Recheck,
    Lost,
}

/** ExternalStorageProvider may return a lower filesystem reader and a FUSE writer for
 * the same document. Pin each descriptor to its own mount. */
internal class StageWriteBinding private constructor(
    private val reader: StageVersion,
    private val writer: StageVersion,
) {
    val splitMount: Boolean get() = reader.device != writer.device

    fun matches(
        read: StageVersion,
        write: StageVersion?,
    ): Boolean {
        if (write == null || !reader.sameFile(read) || !writer.sameFile(write)) return false
        return if (splitMount) read.size == write.size else read == write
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

    /** Never turn a changed descriptor into permission to continue. A metadata-only
     * update can at most request a new full proof followed by another path lookup. */
    fun pathStatus(
        atPath: () -> StageVersion?,
        held: () -> StageVersion?,
        guard: () -> Unit,
    ): StagePathStatus {
        guard()
        val named = atPath() ?: return StagePathStatus.Lost
        guard()
        val pinned = held() ?: return StagePathStatus.Lost
        if (this == named && named == pinned) return StagePathStatus.Current
        if (this != named && !metadataAdvanced(named)) return StagePathStatus.Lost
        if (named != pinned && !named.metadataAdvanced(pinned)) return StagePathStatus.Lost
        return StagePathStatus.Recheck
    }

    /** A completed comparison can be reused only while the live path and the
     * retained inode still agree. A one-off ctime change requires all bytes again. */
    fun cleanupProof(
        atPath: () -> StageVersion?,
        held: () -> StageVersion?,
        reverify: () -> StageVersion?,
    ): StageVersion? {
        when (pathStatus(atPath, held) {}) {
            StagePathStatus.Current -> return this
            StagePathStatus.Lost -> return null
            StagePathStatus.Recheck -> {
                val checked = reverify() ?: return null
                if (!canRecheck(checked)) return null
                return checked.takeIf { it.pathStatus(atPath, held) {} == StagePathStatus.Current }
            }
        }
    }

    /** Android may finish publishing the just-created empty file during its first
     * read. Only a stable EOF on the original empty inode can settle this case. */
    fun verifyEmpty(
        stat: () -> StageVersion?,
        atEnd: () -> Boolean,
    ): StageVersion? {
        if (size != 0L) return null
        var previous = this
        repeat(2) {
            val current = stat() ?: return null
            if (previous != current && !previous.metadataAdvanced(current)) return null
            if (!atEnd()) return null
            val after = stat() ?: return null
            if (current == after) return current
            if (!current.metadataAdvanced(after)) return null
            previous = after
        }
        return null
    }

    /** Both a slow proof and a directory listing can become stale. Inspect the
     * current name after them and only act on the exact version that was approved. */
    fun readyToMove(
        directoryMatches: () -> Boolean,
        atPath: () -> StageVersion?,
        held: () -> StageVersion?,
        finalNames: (() -> Boolean)? = null,
        guard: () -> Unit,
    ): Boolean {
        if (pathStatus(atPath, held, guard) != StagePathStatus.Current) return false
        if (!directoryMatches()) return false
        if (pathStatus(atPath, held, guard) != StagePathStatus.Current) return false
        // For a rename, inspect both names together AFTER the last provider open.
        // Only the live grant and a stat of the pinned descriptor follow this query.
        if (finalNames == null) return true
        if (!finalNames()) return false
        guard()
        return held() == this
    }

    /** Only a pinned system split mount supplies a payload. A ctime change alone is not
     * proof of ownership. Require a complete, stable byte comparison for that exact prefix. */
    fun verifyReader(
        written: Int,
        splitMountContents: ByteArray?,
        stat: () -> StageVersion?,
        matches: (ByteArray, Int, Int) -> Boolean,
    ): StageVersion? {
        if (size != written.toLong()) return null
        var observed = stat() ?: return null
        if (this == observed) return observed
        val contents = splitMountContents ?: return null
        if (written !in 1..contents.size || !canRecheck(observed)) return null
        // If the provider updates metadata during the read, start the comparison over once.
        repeat(2) {
            var offset = 0
            while (offset < written) {
                val count = minOf(STAGE_VERIFY_SIZE, written - offset)
                if (!matches(contents, offset, count)) return null
                offset += count
            }
            val after = stat() ?: return null
            if (after == observed) return after
            if (!observed.canRecheck(after)) return null
            observed = after
        }
        return null
    }

    private fun canRecheck(observed: StageVersion): Boolean = size > 0 && metadataAdvanced(observed)

    fun metadataAdvanced(observed: StageVersion): Boolean =
        sameFile(observed) &&
            size == observed.size &&
            modified == observed.modified &&
            modifiedNanos == observed.modifiedNanos &&
            (observed.changed > changed || observed.changed == changed && observed.nanos > nanos)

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
