package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** Only validated packages enter the FileProvider directory. Partials stay private and survive a stopped job. */
internal class AppUpdateStore(
    private val root: File,
    private val open: (ClientRelease, Long) -> Response,
    private val matchesInstalledApp: (File, ClientRelease) -> Boolean,
) {
    private val installedFiles = File(root, "ready")
    private val metadata = File(root, "release.json")
    private fun partial(target: ClientRelease) = File(root, "${target.fileId}.part.apk")
    private fun apk(target: ClientRelease) = File(installedFiles, "${target.fileId}.apk")

    fun cached(currentCode: Long): ClientRelease? = runCatching {
        if (!metadata.isFile || metadata.length() > 8192L) return null
        ClientRelease.restored(metadata.readText())?.takeIf { it.code > currentCode }
    }.getOrNull()

    fun save(target: ClientRelease?) {
        if (target == null) {
            metadata.delete()
            return
        }
        root.mkdirs()
        val pending = File(root, "release.tmp")
        pending.writeText(target.saved())
        if (!pending.renameTo(metadata)) throw IOException("Update cache")
    }

    private val paused = File(root, "paused")
    fun paused(target: ClientRelease) = runCatching { paused.readText() == target.fileId }.getOrDefault(false)
    fun pause(target: ClientRelease) {
        root.mkdirs()
        runCatching { paused.writeText(target.fileId) }
    }

    fun spaceLow(target: ClientRelease): Boolean {
        val remaining = target.bytes - partial(target).length()
        return root.isDirectory && !ready(target) && remaining > 0 && root.usableSpace < remaining
    }

    fun progress(target: ClientRelease) =
        (100L * partial(target).length() / target.bytes).coerceIn(0L, 100L).toInt()

    fun staged(target: ClientRelease) = partial(target).length() == target.bytes || ready(target)

    fun prune(keep: ClientRelease?) {
        if (keep == null || !paused(keep)) paused.delete()
        val retained = keep?.let { setOf(apk(it), partial(it)) }.orEmpty()
        for (dir in listOf(root, installedFiles)) {
            dir.listFiles()?.forEach { file ->
                if (file !in retained && file.extension == "apk" && file.isFile) file.delete()
            }
        }
    }

    fun ready(target: ClientRelease): Boolean = apk(target).length() == target.bytes

    private fun valid(file: File, target: ClientRelease): Boolean {
        if (!file.isFile || file.length() != target.bytes) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        if (digest.digest().toByteString().hex() != target.sha256) return false
        // The OS can fail to inspect an intact file. Keep it private for a local recheck.
        if (!matchesInstalledApp(file, target)) throw IOException("Package not verified")
        return true
    }

    fun checked(target: ClientRelease): File? {
        val file = apk(target)
        if (valid(file, target)) {
            paused.delete()
            return file
        }
        file.delete()
        return null
    }

    suspend fun fetch(
        target: ClientRelease,
        allowed: () -> Boolean,
        progress: (Int) -> Unit,
    ): File {
        val complete = staged(target)
        checked(target)?.let { return it }
        if (complete && !staged(target)) throw IOException("Invalid cache")
        val context = currentCoroutineContext()
        fun checkTransfer() {
            context.ensureActive()
            if (!allowed()) throw IOException("Transfer paused")
        }

        context.ensureActive()
        root.mkdirs()
        val part = partial(target)
        if (part.length() > target.bytes) part.delete()
        val offset = part.length()
        if (offset < target.bytes) {
            checkTransfer()
            if (spaceLow(target)) throw IOException("Storage full")
            open(target, offset).use { response ->
                val resume = when (response.code) {
                    200 -> false // Servers may ignore Range and return the entire file.
                    206 -> {
                        val expected = "bytes $offset-${target.bytes - 1}/${target.bytes}"
                        if (response.header("Content-Range") != expected) {
                            throw IOException("Unexpected range")
                        }
                        true
                    }
                    416 -> {
                        part.delete()
                        throw IOException("Range unavailable")
                    }
                    else -> throw IOException("Package unavailable")
                }
                var done = offset
                val length = response.body.contentLength()
                if (length >= 0 && length != target.bytes - (if (resume) offset else 0L) && (resume || length > target.bytes)) {
                    throw IOException("Unexpected size")
                }
                checkTransfer()
                if (!resume && offset > 0 && length != target.bytes) throw IOException("Cannot resume")
                val input = response.body.source()
                // A server may ignore Range. Do not truncate the saved prefix if the full response also stalls.
                if (!resume && offset > 0) {
                    var skip = offset
                    while (skip > 0L) {
                        checkTransfer()
                        val n = minOf(skip, 256L * 1024)
                        input.skip(n)
                        skip -= n
                    }
                }
                FileOutputStream(part, offset > 0).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var previous = -1
                    var sincePolicyCheck = 0
                    while (true) {
                        context.ensureActive()
                        val n = input.read(buffer)
                        if (n == -1) break
                        if (done + n > target.bytes) throw IOException("Package overflow")
                        output.write(buffer, 0, n)
                        done += n
                        sincePolicyCheck += n
                        val percent = (done * 100 / target.bytes).toInt()
                        if (percent != previous || sincePolicyCheck >= 256 * 1024) {
                            checkTransfer()
                            sincePolicyCheck = 0
                            if (percent != previous) progress(percent)
                            previous = percent
                        }
                    }
                }
                if (done != target.bytes) throw IOException("Incomplete package")
            }
        }
        progress(100)
        context.ensureActive()
        if (!valid(part, target)) {
            part.delete()
            throw IOException("Invalid update")
        }
        context.ensureActive()
        installedFiles.mkdirs()
        return apk(target).also {
            if (!part.renameTo(it)) throw IOException("Package unavailable")
            paused.delete()
        }
    }
}
