package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Only validated packages enter the FileProvider directory. Partials stay private and survive a stopped job. */
internal class AppUpdateStore(
    private val root: File,
    private val open: (ClientRelease, Long, UpdateRequest) -> Response,
    private val matchesInstalledApp: (File, ClientRelease) -> Boolean,
) {
    private val installedFiles = File(root, "ready")
    private val metadata = File(root, "release.json")

    private fun partial(target: ClientRelease) = File(root, "${target.fileId}.part.apk")

    private fun apk(target: ClientRelease) = File(installedFiles, "${target.fileId}.apk")

    fun cached(currentCode: Long): ClientRelease? =
        runCatching {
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
        Files.move(pending.toPath(), metadata.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private val paused = File(root, "paused")
    private val userPaused = File(root, "user-paused")
    private val withdrawn = File(root, "withdrawn-ids")
    private val withdrawnLock = Any()

    fun loadWithdrawnIds(): Set<String> = synchronized(withdrawnLock) { loadWithdrawnIdsUnlocked() }

    private fun loadWithdrawnIdsUnlocked(): Set<String> =
        runCatching {
            if (!withdrawn.isFile || withdrawn.length() !in 1..16_384L) return emptySet()
            withdrawn
                .readLines()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .toSet()
        }.getOrDefault(emptySet())

    fun recordWithdrawn(fileId: String) {
        val clean = fileId.trim()
        if (clean.isEmpty()) return
        synchronized(withdrawnLock) {
            root.mkdirs()
            val updated = (loadWithdrawnIdsUnlocked() + clean).toList().takeLast(64)
            writeWithdrawnUnlocked(updated.joinToString("\n"))
        }
    }

    fun clearWithdrawn(fileId: String) {
        val clean = fileId.trim()
        if (clean.isEmpty()) return
        synchronized(withdrawnLock) {
            val existing = loadWithdrawnIdsUnlocked()
            if (clean !in existing) return
            val remaining = existing - clean
            if (remaining.isEmpty()) {
                runCatching { withdrawn.delete() }
                return
            }
            writeWithdrawnUnlocked(remaining.joinToString("\n"))
        }
    }

    private fun writeWithdrawnUnlocked(payload: String) {
        val pending = File(root, "withdrawn-ids.tmp")
        runCatching {
            pending.writeText(payload)
            Files.move(pending.toPath(), withdrawn.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure {
            runCatching { pending.delete() }
            runCatching { withdrawn.writeText(payload) }
        }
    }

    fun isUserPaused(target: ClientRelease): Boolean =
        runCatching {
            if (!userPaused.isFile || userPaused.length() !in 1..256L) return false
            userPaused.readText().trim() == target.fileId
        }.getOrDefault(false)

    fun markUserPaused(target: ClientRelease) {
        root.mkdirs()
        runCatching {
            val pending = File(root, "user-paused.tmp")
            pending.writeText(target.fileId)
            Files.move(pending.toPath(), userPaused.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { runCatching { userPaused.writeText(target.fileId) } }
    }

    fun clearUserPaused(target: ClientRelease? = null) {
        if (target == null || isUserPaused(target)) {
            runCatching { userPaused.delete() }
        }
    }

    fun clearPausedIfMatches(target: ClientRelease) {
        if (pauseReason(target) != null) {
            runCatching { paused.delete() }
        }
    }

    // Old pause markers contained only the file ID. An unknown reason still blocks automatic retries.
    fun pauseReason(target: ClientRelease): UpdateIssue? =
        runCatching {
            if (paused.length() !in 1..512L) return null
            val marker = paused.readText()
            if (marker.substringBefore('\n') != target.fileId) return null
            val name = marker.substringAfter('\n', "")
            UpdateIssue.entries.find { it.name == name } ?: UpdateIssue.Unavailable
        }.getOrNull()

    fun pause(
        target: ClientRelease,
        issue: UpdateIssue,
    ) {
        root.mkdirs()
        runCatching {
            val pending = File(root, "paused.tmp")
            pending.writeText("${target.fileId}\n${issue.name}")
            Files.move(pending.toPath(), paused.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { runCatching { paused.writeText(target.fileId) } }
        if (issue.incompatible) {
            apk(target).delete()
            partial(target).delete()
        }
    }

    fun spaceLow(target: ClientRelease): Boolean {
        val remaining = target.bytes - partial(target).length()
        return root.isDirectory && !ready(target) && remaining > 0 && root.usableSpace < remaining
    }

    fun received(target: ClientRelease) = if (ready(target)) target.bytes else partial(target).length()

    fun progress(target: ClientRelease) = (100L * received(target) / target.bytes).coerceIn(0L, 100L).toInt()

    fun staged(target: ClientRelease) = partial(target).length() == target.bytes || ready(target)

    fun deletePackageFiles(target: ClientRelease) {
        apk(target).delete()
        partial(target).delete()
    }

    fun prune(
        keep: ClientRelease?,
        preservePaused: Boolean = false,
    ) {
        // Never read then delete a marker belonging to an active release during pruning.
        // A previous build may be replacing it. pauseReason already matches the exact file.
        if (keep == null) {
            if (!preservePaused) paused.delete()
            userPaused.delete()
        } else if (!isUserPaused(keep)) {
            userPaused.delete()
        }
        val retained = keep?.let { setOf(apk(it), partial(it)) }.orEmpty()
        for (dir in listOf(root, installedFiles)) {
            dir.listFiles()?.forEach { file ->
                if (file !in retained && file.extension == "apk" && file.isFile) file.delete()
            }
        }
    }

    fun ready(target: ClientRelease): Boolean = apk(target).length() == target.bytes

    private fun verify(
        file: File,
        target: ClientRelease,
    ) {
        if (!file.isFile) throw UpdateFailure(UpdateIssue.Missing)
        val length = file.length()
        if (length != target.bytes) {
            file.delete()
            throw UpdateFailure(UpdateIssue.Size, actual = length)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        val actual = digest.digest().toByteString().hex()
        if (actual != target.sha256) {
            file.delete()
            throw UpdateFailure(UpdateIssue.Digest, actual = length, digest = actual)
        }
        // The OS can fail to inspect an intact file. Keep it private for a local recheck.
        if (!matchesInstalledApp(file, target)) throw UpdateFailure(UpdateIssue.Signer)
    }

    fun checked(target: ClientRelease): File? {
        val file = apk(target)
        if (!file.exists()) return null
        verify(file, target)
        paused.delete()
        userPaused.delete()
        return file
    }

    suspend fun fetch(
        target: ClientRelease,
        allowed: () -> Boolean,
        operation: UpdateRequest = UpdateRequest(),
        localOnly: Boolean = false,
        onTransfer: (done: Long, total: Long, bytesPerSecond: Long) -> Unit = { _, _, _ -> },
        progress: (Int) -> Unit,
    ): File {
        checked(target)?.let {
            onTransfer(target.bytes, target.bytes, 0L)
            return it
        }
        if (localOnly && !staged(target)) throw UpdateFailure(UpdateIssue.Missing)
        val context = currentCoroutineContext()

        fun checkTransfer() {
            context.ensureActive()
            if (operation.stopped || !allowed()) throw IOException("Transfer paused")
        }

        context.ensureActive()
        root.mkdirs()
        val part = partial(target)
        if (part.length() > target.bytes) part.delete()
        val offset = part.length()
        if (offset < target.bytes) {
            checkTransfer()
            if (spaceLow(target)) throw UpdateFailure(UpdateIssue.Storage, actual = root.usableSpace)
            open(target, offset, operation).use { response ->
                val resume =
                    when (response.code) {
                        200 -> false // Servers may ignore Range and return the entire file.
                        206 -> {
                            val expected = "bytes $offset-${target.bytes - 1}/${target.bytes}"
                            if (response.header("Content-Range") != expected) {
                                throw UpdateFailure(UpdateIssue.Range, response.code)
                            }
                            true
                        }
                        404, 410 -> throw UpdateFailure(UpdateIssue.Withdrawn, response.code)
                        416 -> {
                            part.delete()
                            throw UpdateFailure(UpdateIssue.Range, response.code)
                        }
                        else -> throw UpdateFailure(UpdateIssue.Http, response.code)
                    }
                var done = offset
                val length = response.body.contentLength()
                if (length >= 0 && length != target.bytes - (if (resume) offset else 0L) && (resume || length > target.bytes)) {
                    throw UpdateFailure(UpdateIssue.Size, response.code, length)
                }
                checkTransfer()
                if (!resume && offset > 0 && length != target.bytes) throw UpdateFailure(UpdateIssue.Range, response.code, length)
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
                    var windowStartNs = System.nanoTime()
                    var windowBytes = 0L
                    var smoothedBps = 0L
                    onTransfer(done, target.bytes, 0L)
                    while (true) {
                        context.ensureActive()
                        val n = input.read(buffer)
                        if (n == -1) break
                        if (done + n > target.bytes) throw UpdateFailure(UpdateIssue.Size, response.code, done + n)
                        output.write(buffer, 0, n)
                        done += n
                        windowBytes += n
                        sincePolicyCheck += n
                        val percent = (done * 100 / target.bytes).toInt()
                        val nowNs = System.nanoTime()
                        val elapsedNs = nowNs - windowStartNs
                        val shouldEmitTransfer = elapsedNs >= 250_000_000L
                        if (percent != previous || sincePolicyCheck >= 256 * 1024 || shouldEmitTransfer) {
                            checkTransfer()
                            sincePolicyCheck = 0
                            if (shouldEmitTransfer && elapsedNs > 0L) {
                                val sampleBps = (windowBytes * 1_000_000_000L) / elapsedNs
                                smoothedBps = if (smoothedBps == 0L) sampleBps else (smoothedBps * 3 + sampleBps) / 4
                                windowStartNs = nowNs
                                windowBytes = 0L
                                onTransfer(done, target.bytes, smoothedBps)
                            }
                            if (percent != previous) {
                                progress(percent)
                                if (!shouldEmitTransfer) onTransfer(done, target.bytes, smoothedBps)
                            }
                            previous = percent
                        }
                    }
                }
                if (done != target.bytes) throw UpdateFailure(UpdateIssue.Incomplete, response.code, done)
            }
        }
        onTransfer(target.bytes, target.bytes, 0L)
        progress(100)
        context.ensureActive()
        verify(part, target)
        context.ensureActive()
        installedFiles.mkdirs()
        return apk(target).also {
            if (!part.renameTo(it)) throw UpdateFailure(UpdateIssue.Move)
            paused.delete()
            userPaused.delete()
        }
    }

    fun migrateLegacyCache(legacyDir: File) {
        if (!legacyDir.exists() || legacyDir.canonicalPath == root.canonicalPath) return
        runCatching { legacyDir.deleteRecursively() }
    }
}
