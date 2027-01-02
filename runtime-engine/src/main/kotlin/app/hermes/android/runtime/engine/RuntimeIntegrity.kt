package app.hermes.android.runtime.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/**
 * Integrity verification, staging extraction, atomic swap, and rollback recovery for the
 * immutable extracted PRoot runtime directory (`filesDir/runtime/guest-<sha256>`).
 *
 * Verification is anchored to the APK build-time immutable `assets/runtime-manifest.sha256`
 * covering every regular file (SHA-256 and byte size) and every symlink (exact relative target
 * validated not to escape the runtime root). The local `integrity.sha256` file inside `root` is
 * never trusted on its own; it must match the APK manifest verbatim and every manifest entry is
 * verified against the extracted tree in a single `Files.walkFileTree` pass. That pass rejects
 * unexpected files, symlinks, and special entries, while permitting extra **empty** directories
 * whose paths do not collide with any manifest entry or allowed root marker (`integrity.sha256`,
 * `ready`).
 */
object RuntimeIntegrity {
    class NoSpace : IOException()

    sealed interface ManifestEntry {
        data class FileEntry(
            val sha256: String,
            val size: Long,
        ) : ManifestEntry

        data class SymlinkEntry(
            val target: String,
        ) : ManifestEntry
    }

    class RuntimeManifest(
        val archiveId: String,
        val entries: Map<String, ManifestEntry>,
        val canonicalText: String,
    )

    const val MANIFEST_NAME = "integrity.sha256"
    const val READY_NAME = "ready"
    const val MIN_USABLE_BYTES = 480L * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 16L * 1024 * 1024
    const val MAX_MANIFEST_ENTRIES = 200_000
    const val MAX_MANIFEST_LINE_CHARS = 4096
    private const val ARCHIVE_ID_PREFIX = "archive-id "
    private const val UNPACK_PREFIX = "unpack-"
    private const val CORRUPT_PREFIX = "corrupt-"
    private const val PYTHON3_PATH = "usr/local/bin/python3"
    private const val PYTHON314_PATH = "usr/local/bin/python3.14"
    private const val IO_BUFFER_BYTES = 64 * 1024
    private const val MAX_SIZE_DIGITS = 20
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val BAD_LINK_TARGET_CHARS = charArrayOf(' ', '\t', '\r', '\n', '\u0000', '\\')

    val guestName = Regex("guest-[0-9a-f]{64}")
    private val unpackDirName = Regex("unpack-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val corruptDirName = Regex("corrupt-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    // Minimum required regular files expected to be present in every valid Hermes runtime manifest.
    // Full verification validates every file and symlink listed in assets/runtime-manifest.sha256,
    // not just this subset. `usr/local/bin/python3` may be a regular file or a symlink to `python3.14`.
    val REQUIRED_CORE_FILES: List<String> =
        listOf(
            "app/hermes_cli/main.py",
            "app/install-stamp.json",
            "app/plugins/phone_documents/office.py",
            "runtime/boot.py",
            "runtime/cli.py",
            "runtime/phone_accounts.py",
            PYTHON314_PATH,
        )

    fun ensureRuntime(
        parent: File,
        archiveId: String,
        expectedManifest: String,
        usableSpaceBytes: (File) -> Long = { it.usableSpace },
        extractArchive: (File) -> Unit,
        moveDirectory: (File, File) -> Unit = { source, target -> moveDirectoryDefault(source, target) },
    ): File {
        require(guestName.matches(archiveId))
        val manifest =
            requireNotNull(parseManifest(expectedManifest, archiveId)) {
                "Invalid runtime manifest for $archiveId"
            }
        return ensureRuntime(
            parent = parent,
            archiveId = archiveId,
            expectedManifest = manifest,
            usableSpaceBytes = usableSpaceBytes,
            extractArchive = extractArchive,
            moveDirectory = moveDirectory,
        )
    }

    fun ensureRuntime(
        parent: File,
        archiveId: String,
        expectedManifest: RuntimeManifest,
        usableSpaceBytes: (File) -> Long = { it.usableSpace },
        extractArchive: (File) -> Unit,
        moveDirectory: (File, File) -> Unit = { source, target -> moveDirectoryDefault(source, target) },
    ): File {
        require(guestName.matches(archiveId))
        require(expectedManifest.archiveId == archiveId) {
            "Runtime manifest archive-id mismatch for $archiveId"
        }
        check(!Files.isSymbolicLink(parent.toPath()))
        check(parent.isDirectory || parent.mkdirs())
        check(!Files.isSymbolicLink(parent.toPath()) && parent.isDirectory)
        val root = File(parent, archiveId)
        val parentCanonical = parent.canonicalFile
        val rootPath = root.toPath()
        if (!Files.isSymbolicLink(rootPath) && root.isDirectory) {
            check(root.canonicalFile.parentFile == parentCanonical)
            if (verifyInstalledTree(parent, root, archiveId, expectedManifest)) {
                cleanStagingDirs(parent)
                return root
            }
        }
        // Recover any already-verified staged or backed-up copy BEFORE deleting staging dirs
        // so an interrupted double-rename swap can resume even under zero free bytes.
        recoverVerifiedStagingDir(parent, root, archiveId, expectedManifest, moveDirectory)?.let { recovered ->
            cleanStagingDirs(parent)
            return recovered
        }
        cleanStagingDirs(parent)
        // Check free space and stage/verify the replacement BEFORE moving or deleting any existing root.
        if (usableSpaceBytes(parent) < MIN_USABLE_BYTES) throw NoSpace()
        val tmp = File(parent, UNPACK_PREFIX + UUID.randomUUID())
        check(tmp.mkdir())
        var keepVerifiedTmpForRecovery = false
        try {
            extractArchive(tmp)
            check(verifyStagingTree(tmp, expectedManifest)) { "Extracted runtime failed manifest verification" }
            writeManifest(tmp, expectedManifest)
            val readyFile = File(tmp, READY_NAME)
            check(!Files.isSymbolicLink(readyFile.toPath()) && readyFile.createNewFile())
            swapIntoPlace(
                parent = parent,
                tmp = tmp,
                root = root,
                moveDirectory = moveDirectory,
                onPreserveTmp = { keepVerifiedTmpForRecovery = true },
            )
        } finally {
            if (!keepVerifiedTmpForRecovery && (tmp.exists() || Files.isSymbolicLink(tmp.toPath()))) {
                removeTree(tmp)
            }
        }
        return root
    }

    fun verifyInstalled(
        parent: File,
        root: File,
        archiveId: String,
        expectedManifest: String,
    ): Boolean {
        if (!guestName.matches(archiveId)) return false
        val manifest = parseManifest(expectedManifest, archiveId) ?: return false
        return verifyInstalledTree(parent, root, archiveId, manifest)
    }

    fun verifyStagingTree(
        tmp: File,
        archiveId: String,
        expectedManifest: String,
    ): Boolean {
        if (!guestName.matches(archiveId)) return false
        val manifest = parseManifest(expectedManifest, archiveId) ?: return false
        return verifyStagingTree(tmp, manifest)
    }

    fun parseManifest(
        raw: String,
        archiveId: String,
    ): RuntimeManifest? {
        if (!guestName.matches(archiveId)) return null
        if (raw.isEmpty() || raw.length > MAX_MANIFEST_BYTES) return null
        val entries = linkedMapOf<String, ManifestEntry>()
        var pos = 0
        var lineIndex = 0
        var previousPath: String? = null
        while (pos < raw.length) {
            val nl = raw.indexOf('\n', pos)
            if (nl < 0) return null
            val lineLen = nl - pos
            if (lineLen <= 0 || lineLen > MAX_MANIFEST_LINE_CHARS) return null
            val line = raw.substring(pos, nl)
            if ('\r' in line || '\u0000' in line) return null
            if (lineIndex == 0) {
                if (line != "$ARCHIVE_ID_PREFIX$archiveId") return null
            } else {
                if (entries.size >= MAX_MANIFEST_ENTRIES) return null
                val parsedEntry = parseManifestEntry(line) ?: return null
                val (relPath, entry) = parsedEntry
                if (previousPath != null && relPath <= previousPath) return null
                previousPath = relPath
                entries[relPath] = entry
            }
            lineIndex++
            pos = nl + 1
            // Reject an extra trailing empty line (e.g., ending with "\n\n").
            if (pos == raw.length) break
            if (raw[pos] == '\n') return null
        }
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_MANIFEST_BYTES) return null
        if (entries.isEmpty()) return null
        for (relPath in entries.keys) {
            var slash = relPath.lastIndexOf('/')
            while (slash > 0) {
                if (relPath.substring(0, slash) in entries) return null
                slash = relPath.lastIndexOf('/', slash - 1)
            }
        }
        for (corePath in REQUIRED_CORE_FILES) {
            if (entries[corePath] !is ManifestEntry.FileEntry) return null
        }
        val python3Entry = entries[PYTHON3_PATH] ?: return null
        if (python3Entry is ManifestEntry.SymlinkEntry &&
            resolveNormalizedTarget(PYTHON3_PATH, python3Entry.target) != PYTHON314_PATH
        ) {
            return null
        }
        return RuntimeManifest(archiveId = archiveId, entries = entries, canonicalText = raw)
    }

    fun cleanStagingDirs(parent: File) {
        parent
            .listFiles()
            ?.filter { unpackDirName.matches(it.name) || corruptDirName.matches(it.name) }
            ?.forEach(::removeTree)
    }

    fun removeTree(dir: File) {
        val path = dir.toPath()
        if (!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            dir.listFiles()?.forEach(::removeTree)
        }
        runCatching { Files.deleteIfExists(path) }
    }

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return sha256Hex(file.toPath(), digest, ByteArray(IO_BUFFER_BYTES))
    }

    private fun sha256Hex(
        file: Path,
        digest: MessageDigest,
        buffer: ByteArray,
    ): String {
        digest.reset()
        Files.newInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexLower()
    }

    private fun matchesFileDigestAndSize(
        file: Path,
        expectedSize: Long,
        expectedSha256: String,
        digest: MessageDigest,
        buffer: ByteArray,
    ): Boolean {
        digest.reset()
        var total = 0L
        Files.newInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > expectedSize) return false
                digest.update(buffer, 0, read)
            }
        }
        return total == expectedSize && digest.digest().toHexLower() == expectedSha256
    }

    private fun ByteArray.toHexLower(): String {
        val out = CharArray(size * 2)
        for (i in indices) {
            val value = this[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[value ushr 4]
            out[i * 2 + 1] = HEX_CHARS[value and 0x0F]
        }
        return String(out)
    }

    fun readBoundedUtf8(
        input: InputStream,
        maxBytes: Long,
    ): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        if (total == 0L) return null
        val decoder =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching { decoder.decode(ByteBuffer.wrap(out.toByteArray())).toString() }.getOrNull()
    }

    private fun verifyStagingTree(
        tmp: File,
        manifest: RuntimeManifest,
    ): Boolean =
        runCatching {
            val tmpPath = tmp.toPath()
            if (Files.isSymbolicLink(tmpPath) || !tmp.isDirectory) return@runCatching false
            verifyTreeEntries(tmp, tmp.canonicalFile, manifest, allowInstalledMarkers = false)
        }.getOrDefault(false)

    private fun recoverVerifiedStagingDir(
        parent: File,
        root: File,
        archiveId: String,
        manifest: RuntimeManifest,
        moveDirectory: (File, File) -> Unit,
    ): File? {
        val candidates =
            parent
                .listFiles()
                ?.filter { dir ->
                    (unpackDirName.matches(dir.name) || corruptDirName.matches(dir.name)) &&
                        !Files.isSymbolicLink(dir.toPath()) &&
                        dir.isDirectory
                }?.sortedBy { if (unpackDirName.matches(it.name)) 0 else 1 }
                ?: return null
        for (candidate in candidates) {
            if (!verifyCandidateInstalledTree(parent, candidate, archiveId, manifest)) continue
            swapIntoPlace(parent, candidate, root, moveDirectory)
            if (verifyInstalledTree(parent, root, archiveId, manifest)) return root
        }
        return null
    }

    private fun verifyCandidateInstalledTree(
        parent: File,
        candidate: File,
        archiveId: String,
        manifest: RuntimeManifest,
    ): Boolean {
        if (!guestName.matches(archiveId) || manifest.archiveId != archiveId) return false
        return runCatching {
            if (Files.isSymbolicLink(parent.toPath()) || !parent.isDirectory) return@runCatching false
            if (Files.isSymbolicLink(candidate.toPath()) || !candidate.isDirectory) return@runCatching false
            val parentCanonical = parent.canonicalFile
            val candidateCanonical = candidate.canonicalFile
            if (candidateCanonical.parentFile != parentCanonical) return@runCatching false
            verifyInstalledContents(candidate, candidateCanonical, manifest)
        }.getOrDefault(false)
    }

    private fun verifyInstalledTree(
        parent: File,
        root: File,
        archiveId: String,
        manifest: RuntimeManifest,
    ): Boolean {
        if (!guestName.matches(archiveId) || manifest.archiveId != archiveId) return false
        return runCatching {
            if (Files.isSymbolicLink(parent.toPath()) || !parent.isDirectory) return@runCatching false
            if (Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return@runCatching false
            val parentCanonical = parent.canonicalFile
            val rootCanonical = root.canonicalFile
            if (rootCanonical.parentFile != parentCanonical || rootCanonical.name != archiveId) {
                return@runCatching false
            }
            verifyInstalledContents(root, rootCanonical, manifest)
        }.getOrDefault(false)
    }

    private fun verifyInstalledContents(
        dir: File,
        dirCanonical: File,
        manifest: RuntimeManifest,
    ): Boolean {
        val readyFile = File(dir, READY_NAME)
        if (Files.isSymbolicLink(readyFile.toPath()) || !readyFile.isFile) return false
        if (readyFile.canonicalFile != File(dirCanonical, READY_NAME)) return false
        val manifestFile = File(dir, MANIFEST_NAME)
        if (Files.isSymbolicLink(manifestFile.toPath()) || !manifestFile.isFile) return false
        if (manifestFile.canonicalFile != File(dirCanonical, MANIFEST_NAME)) return false
        val expectedBytes = manifest.canonicalText.toByteArray(Charsets.UTF_8)
        if (!matchesExactBytes(manifestFile, expectedBytes)) return false
        return verifyTreeEntries(
            root = dir,
            rootCanonical = dirCanonical,
            manifest = manifest,
            allowInstalledMarkers = true,
        )
    }

    // Single non-following walk verifies every manifest file/symlink, rejects unexpected files/symlinks/
    // special entries, and permits extra empty directories only when their paths do not collide.
    private fun verifyTreeEntries(
        root: File,
        rootCanonical: File,
        manifest: RuntimeManifest,
        allowInstalledMarkers: Boolean,
    ): Boolean {
        val rootPath = rootCanonical.toPath()
        val expectedEntries = manifest.entries
        val allowedRootFiles = if (allowInstalledMarkers) setOf(MANIFEST_NAME, READY_NAME) else emptySet()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_BYTES)
        var matchedCount = 0
        var sawManifestFile = false
        var sawReadyFile = false
        var invalid = false

        fun relativePosixPath(path: Path): String {
            val raw = rootPath.relativize(path).toString()
            return if (File.separatorChar == '\\') raw.replace('\\', '/') else raw
        }

        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir == rootPath) return FileVisitResult.CONTINUE
                    if (attrs.isSymbolicLink) {
                        invalid = true
                        return FileVisitResult.TERMINATE
                    }
                    val relPath = relativePosixPath(dir)
                    if (relPath in expectedEntries || relPath in allowedRootFiles) {
                        invalid = true
                        return FileVisitResult.TERMINATE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    val relPath = relativePosixPath(file)
                    if (allowInstalledMarkers && relPath in allowedRootFiles) {
                        if (!attrs.isRegularFile || attrs.isSymbolicLink) {
                            invalid = true
                            return FileVisitResult.TERMINATE
                        }
                        if (relPath == MANIFEST_NAME) sawManifestFile = true
                        if (relPath == READY_NAME) sawReadyFile = true
                        return FileVisitResult.CONTINUE
                    }
                    val entry = expectedEntries[relPath]
                    if (entry == null || attrs.isOther) {
                        invalid = true
                        return FileVisitResult.TERMINATE
                    }
                    val ok =
                        when (entry) {
                            is ManifestEntry.FileEntry -> {
                                attrs.isRegularFile &&
                                    !attrs.isSymbolicLink &&
                                    attrs.size() == entry.size &&
                                    matchesFileDigestAndSize(file, entry.size, entry.sha256, digest, buffer)
                            }
                            is ManifestEntry.SymlinkEntry -> {
                                if (!attrs.isSymbolicLink) {
                                    false
                                } else {
                                    val actualTarget = readSymbolicLinkTarget(file)
                                    actualTarget != null &&
                                        actualTarget == entry.target &&
                                        resolveNormalizedTarget(relPath, actualTarget) != null
                                }
                            }
                        }
                    if (!ok) {
                        invalid = true
                        return FileVisitResult.TERMINATE
                    }
                    matchedCount++
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult {
                    invalid = true
                    return FileVisitResult.TERMINATE
                }
            },
        )
        if (invalid || matchedCount != expectedEntries.size) return false
        if (allowInstalledMarkers && (!sawManifestFile || !sawReadyFile)) return false
        return resolvePython3Entry(root, rootCanonical, manifest) != null
    }

    private fun parseManifestEntry(line: String): Pair<String, ManifestEntry>? =
        when {
            line.startsWith("F ") -> parseFileEntry(line)
            line.startsWith("L ") -> parseSymlinkEntry(line)
            else -> null
        }

    private fun parseFileEntry(line: String): Pair<String, ManifestEntry.FileEntry>? {
        val sp2 = line.indexOf(' ', startIndex = 2)
        if (sp2 != 66) return null
        val digest = line.substring(2, sp2)
        if (!isLowerHexDigest(digest)) return null
        val sp3 = line.indexOf(' ', startIndex = sp2 + 1)
        if (sp3 <= sp2 + 1) return null
        val sizeStr = line.substring(sp2 + 1, sp3)
        val size = parseNonNegativeSize(sizeStr) ?: return null
        val relPath = line.substring(sp3 + 1)
        if (!isSafeRelativePath(relPath)) return null
        return relPath to ManifestEntry.FileEntry(sha256 = digest, size = size)
    }

    private fun parseSymlinkEntry(line: String): Pair<String, ManifestEntry.SymlinkEntry>? {
        val sp2 = line.indexOf(' ', startIndex = 2)
        if (sp2 <= 2) return null
        val target = line.substring(2, sp2)
        val relPath = line.substring(sp2 + 1)
        if (!isSafeRelativePath(relPath) || relPath.any { it in BAD_LINK_TARGET_CHARS }) return null
        if (resolveNormalizedTarget(relPath, target) == null) return null
        return relPath to ManifestEntry.SymlinkEntry(target = target)
    }

    private fun isLowerHexDigest(value: String): Boolean {
        if (value.length != 64) return false
        return value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }
    }

    private fun parseNonNegativeSize(value: String): Long? {
        if (value.isEmpty() || value.length > MAX_SIZE_DIGITS) return null
        if (value.length > 1 && value.startsWith('0')) return null
        if (value.any { ch -> ch !in '0'..'9' }) return null
        return value.toLongOrNull()?.takeIf { it >= 0L }
    }

    private fun swapIntoPlace(
        parent: File,
        tmp: File,
        root: File,
        moveDirectory: (File, File) -> Unit,
        onPreserveTmp: () -> Unit = {},
    ) {
        val rootPath = root.toPath()
        val hasExisting = Files.isSymbolicLink(rootPath) || Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)
        if (!hasExisting) {
            moveDirectory(tmp, root)
            return
        }
        val backup = File(parent, CORRUPT_PREFIX + UUID.randomUUID())
        moveDirectory(root, backup)
        try {
            moveDirectory(tmp, root)
        } catch (failure: Throwable) {
            var rolledBack = false
            try {
                moveDirectory(backup, root)
                rolledBack = true
            } catch (rollbackFailure: Throwable) {
                failure.addSuppressed(rollbackFailure)
            }
            if (!rolledBack) onPreserveTmp()
            throw failure
        }
        runCatching { removeTree(backup) }
    }

    private fun writeManifest(
        tmp: File,
        manifest: RuntimeManifest,
    ) {
        check(!Files.isSymbolicLink(tmp.toPath()) && tmp.isDirectory)
        val manifestFile = File(tmp, MANIFEST_NAME)
        val readyFile = File(tmp, READY_NAME)
        check(!manifestFile.exists() && !Files.isSymbolicLink(manifestFile.toPath()))
        check(!readyFile.exists() && !Files.isSymbolicLink(readyFile.toPath()))
        val tempManifest = File.createTempFile("integrity-", ".tmp", tmp)
        try {
            tempManifest.outputStream().use { out ->
                out.write(manifest.canonicalText.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            moveAtomic(tempManifest, manifestFile)
        } finally {
            runCatching { if (tempManifest.exists()) tempManifest.delete() }
        }
    }

    private fun isSafeRelativePath(relPath: String): Boolean {
        if (relPath.isEmpty() || relPath.startsWith('/') || relPath.endsWith('/')) return false
        if ('\\' in relPath || '\u0000' in relPath || '\r' in relPath || '\n' in relPath) return false
        if (relPath == MANIFEST_NAME || relPath == READY_NAME) return false
        val segments = relPath.split('/')
        return segments.none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun resolveNormalizedTarget(
        relPath: String,
        target: String,
    ): String? {
        if (target.isEmpty() || target.startsWith('/')) return null
        if (target.any { it in BAD_LINK_TARGET_CHARS }) return null
        val stack = ArrayDeque<String>()
        relPath.split('/').dropLast(1).forEach(stack::addLast)
        for (segment in target.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> {
                    if (stack.isEmpty()) return null
                    stack.removeLast()
                }
                else -> stack.addLast(segment)
            }
        }
        if (stack.isEmpty()) return null
        return stack.joinToString("/")
    }

    private fun resolveSafeDirectory(
        root: File,
        rootCanonical: File,
        relDir: String,
    ): File? {
        val segments = relDir.split('/')
        var current = root
        var expected = rootCanonical.toPath()
        for (segment in segments) {
            current = File(current, segment)
            expected = expected.resolve(segment)
            if (Files.isSymbolicLink(current.toPath()) || !current.isDirectory) return null
        }
        val currentCanonical = current.canonicalFile.toPath()
        return if (currentCanonical.startsWith(rootCanonical.toPath()) && currentCanonical == expected) {
            current
        } else {
            null
        }
    }

    private fun resolveSafeRegularFile(
        root: File,
        rootCanonical: File,
        relPath: String,
    ): File? {
        if (!isSafeRelativePath(relPath)) return null
        val segments = relPath.split('/')
        var current = root
        var expected = rootCanonical.toPath()
        for (segment in segments.dropLast(1)) {
            current = File(current, segment)
            expected = expected.resolve(segment)
            if (Files.isSymbolicLink(current.toPath()) || !current.isDirectory) return null
        }
        val leafName = segments.last()
        val leaf = File(current, leafName)
        expected = expected.resolve(leafName)
        if (Files.isSymbolicLink(leaf.toPath()) || !leaf.isFile) return null
        val leafCanonical = leaf.canonicalFile.toPath()
        return if (leafCanonical.startsWith(rootCanonical.toPath()) && leafCanonical == expected) {
            leaf
        } else {
            null
        }
    }

    private fun readSymbolicLinkTarget(linkPath: Path): String? {
        val raw = runCatching { Files.readSymbolicLink(linkPath).toString() }.getOrNull() ?: return null
        val normalized = if (File.separatorChar == '\\') raw.replace('\\', '/') else raw
        if (normalized.isEmpty() || normalized.any { it in BAD_LINK_TARGET_CHARS }) return null
        return normalized
    }

    private fun resolvePython3Entry(
        root: File,
        rootCanonical: File,
        manifest: RuntimeManifest,
    ): File? {
        val binDir = resolveSafeDirectory(root, rootCanonical, "usr/local/bin") ?: return null
        val entry = File(binDir, "python3")
        val manifestEntry = manifest.entries[PYTHON3_PATH] ?: return null
        return when (manifestEntry) {
            is ManifestEntry.SymlinkEntry -> {
                if (!Files.isSymbolicLink(entry.toPath())) return null
                val expectedTarget = File(rootCanonical, PYTHON314_PATH)
                val targetFile = resolveSafeRegularFile(root, rootCanonical, PYTHON314_PATH) ?: return null
                if (targetFile.canonicalFile == expectedTarget && entry.canonicalFile == expectedTarget) {
                    entry
                } else {
                    null
                }
            }
            is ManifestEntry.FileEntry -> {
                if (Files.isSymbolicLink(entry.toPath()) || !entry.isFile) return null
                if (entry.canonicalFile == File(rootCanonical, PYTHON3_PATH)) entry else null
            }
        }
    }

    private fun matchesExactBytes(
        file: File,
        expected: ByteArray,
    ): Boolean {
        if (file.length() != expected.size.toLong()) return false
        val buf = ByteArray(IO_BUFFER_BYTES)
        var offset = 0
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                if (offset + read > expected.size) return false
                for (i in 0 until read) {
                    if (buf[i] != expected[offset + i]) return false
                }
                offset += read
            }
        }
        return offset == expected.size
    }

    fun moveDirectoryDefault(
        source: File,
        target: File,
    ) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath())
        }
    }

    private fun moveAtomic(
        temp: File,
        target: File,
    ) {
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
