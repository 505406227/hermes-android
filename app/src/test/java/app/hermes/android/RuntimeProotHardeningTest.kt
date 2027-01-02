package app.hermes.android

import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.RuntimeIntegrity
import app.hermes.android.gateway.ToolHosts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RuntimeProotHardeningTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val archiveId = "guest-${"a".repeat(64)}"

    private fun sha256Text(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun coreContents(
        bootContent: String = "print('boot-ok')\n",
        extraFiles: Map<String, String> = emptyMap(),
    ): Map<String, String> =
        buildMap {
            for (relPath in RuntimeIntegrity.REQUIRED_CORE_FILES) {
                put(
                    relPath,
                    when (relPath) {
                        "runtime/boot.py" -> bootContent
                        "app/install-stamp.json" -> """{"baseVersion":"1.1.2"}"""
                        else -> "# $relPath\n"
                    },
                )
            }
            putAll(extraFiles)
        }

    private fun buildManifest(
        id: String = archiveId,
        files: Map<String, String> = coreContents(),
        symlinks: Map<String, String> = emptyMap(),
        includeRegularPython3: Boolean = "usr/local/bin/python3" !in symlinks,
    ): String {
        val allFiles =
            if (includeRegularPython3 && "usr/local/bin/python3" !in files) {
                files + ("usr/local/bin/python3" to "# usr/local/bin/python3\n")
            } else {
                files
            }
        val entries = sortedMapOf<String, String>()
        for ((relPath, content) in allFiles) {
            val bytes = content.toByteArray(Charsets.UTF_8)
            val hash = sha256Text(content)
            entries[relPath] = "F $hash ${bytes.size} $relPath"
        }
        for ((relPath, target) in symlinks) {
            entries[relPath] = "L $target $relPath"
        }
        return buildString {
            append("archive-id ").append(id).append('\n')
            for (line in entries.values) {
                append(line).append('\n')
            }
        }
    }

    private fun writeRuntimeFiles(
        dir: File,
        files: Map<String, String> = coreContents(),
        python3AsSymlink: Boolean = false,
        symlinks: Map<String, String> = emptyMap(),
    ): Boolean {
        val toWrite =
            if (!python3AsSymlink && "usr/local/bin/python3" !in files && "usr/local/bin/python3" !in symlinks) {
                files + ("usr/local/bin/python3" to "# usr/local/bin/python3\n")
            } else {
                files
            }
        for ((relPath, content) in toWrite) {
            val file = File(dir, relPath)
            file.parentFile?.mkdirs()
            file.writeText(content)
        }
        val links =
            if (python3AsSymlink) {
                symlinks + ("usr/local/bin/python3" to "python3.14")
            } else {
                symlinks
            }
        for ((relPath, target) in links) {
            val linkFile = File(dir, relPath)
            linkFile.parentFile?.mkdirs()
            if (!tryCreateSymlink(linkFile, File(target))) return false
        }
        return true
    }

    private fun seedStateFiles(noBackupDir: File): Map<File, String> {
        val homeDir = File(noBackupDir, "hermes-home").apply { mkdirs() }
        val stateDir = File(noBackupDir, ToolHosts.STATE_DIR_NAME).apply { mkdirs() }
        val sentinel = File(homeDir, "sentinel.txt").apply { writeText("preserve-home\n") }
        val index = File(noBackupDir, ToolHosts.HOSTS_INDEX_FILE).apply { writeText("""{"docs":"mcp.example.com"}""") }
        val hosts =
            File(stateDir, ToolHosts.HOSTS_FILE_NAME).apply {
                writeText("${ToolHosts.DEFAULT_HOSTS}# account nous\n")
            }
        return mapOf(
            sentinel to "preserve-home\n",
            index to """{"docs":"mcp.example.com"}""",
            hosts to "${ToolHosts.DEFAULT_HOSTS}# account nous\n",
        )
    }

    private fun assertStateFilesUnchanged(expected: Map<File, String>) {
        for ((file, content) in expected) {
            assertTrue("Expected state file to remain: ${file.name}", file.isFile)
            assertEquals("State file changed unexpectedly: ${file.name}", content, file.readText())
        }
    }

    private fun assertNoStagingDirs(parent: File) {
        val leftover =
            parent
                .listFiles()
                .orEmpty()
                .filter { it.name.startsWith("unpack-") || it.name.startsWith("corrupt-") }
        assertTrue("Unexpected staging dirs: $leftover", leftover.isEmpty())
    }

    private fun tryCreateSymlink(
        link: File,
        target: File,
    ): Boolean =
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: FileSystemException) {
            false
        } catch (_: SecurityException) {
            false
        }

    @Test
    fun validReadyAndManifestReusesExistingRootWithoutReextracting() {
        val parent = temp.newFolder("runtime")
        val files = coreContents(extraFiles = mapOf("deps/sample.py" to "VALUE = 1\n"))
        val expectedManifest = buildManifest(files = files)
        val extractions = AtomicInteger(0)

        val first =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp ->
                    extractions.incrementAndGet()
                    writeRuntimeFiles(tmp, files = files)
                },
            )
        val manifest = File(first, RuntimeIntegrity.MANIFEST_NAME)
        assertTrue(manifest.isFile)
        assertTrue(File(first, RuntimeIntegrity.READY_NAME).isFile)
        assertEquals(expectedManifest, manifest.readText(Charsets.UTF_8))

        val second =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { 0L },
                extractArchive = {
                    extractions.incrementAndGet()
                    fail("Valid runtime should be reused without re-extracting")
                },
            )
        assertEquals(first.canonicalFile, second.canonicalFile)
        assertEquals(1, extractions.get())
    }

    @Test
    fun legacyDirWithoutManifestAndLowSpaceThrowsNoSpaceAndPreservesLegacyAndHome() {
        val parent = temp.newFolder("runtime")
        val noBackup = temp.newFolder("no-backup")
        val state = seedStateFiles(noBackup)
        val legacyRoot = File(parent, archiveId).apply { mkdirs() }
        writeRuntimeFiles(legacyRoot, files = coreContents(bootContent = "print('legacy')\n"))
        File(legacyRoot, RuntimeIntegrity.READY_NAME).writeText("")
        val extractCalled = AtomicBoolean(false)
        val expectedManifest = buildManifest(files = coreContents(bootContent = "print('verified')\n"))

        var returned: File? = null
        try {
            returned =
                RuntimeIntegrity.ensureRuntime(
                    parent = parent,
                    archiveId = archiveId,
                    expectedManifest = expectedManifest,
                    usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES - 1L },
                    extractArchive = {
                        extractCalled.set(true)
                        writeRuntimeFiles(it, files = coreContents(bootContent = "print('verified')\n"))
                    },
                )
            fail("Expected RuntimeIntegrity.NoSpace")
        } catch (_: RuntimeIntegrity.NoSpace) {
            // expected
        }

        assertNull("Legacy unverified dir must never be returned", returned)
        assertFalse(extractCalled.get())
        assertTrue(legacyRoot.isDirectory)
        assertEquals("print('legacy')\n", File(legacyRoot, "runtime/boot.py").readText())
        assertTrue(File(legacyRoot, RuntimeIntegrity.READY_NAME).isFile)
        assertFalse(File(legacyRoot, RuntimeIntegrity.MANIFEST_NAME).exists())
        assertNoStagingDirs(parent)
        assertStateFilesUnchanged(state)
    }

    @Test
    fun legacyDirWithMidExtractFailureCleansStagingAndPreservesLegacyAndHome() {
        val parent = temp.newFolder("runtime")
        val noBackup = temp.newFolder("no-backup")
        val state = seedStateFiles(noBackup)
        val legacyRoot = File(parent, archiveId).apply { mkdirs() }
        writeRuntimeFiles(legacyRoot, files = coreContents(bootContent = "print('legacy')\n"))
        File(legacyRoot, RuntimeIntegrity.READY_NAME).writeText("")
        val expectedManifest = buildManifest(files = coreContents(bootContent = "print('fresh')\n"))

        var returned: File? = null
        try {
            returned =
                RuntimeIntegrity.ensureRuntime(
                    parent = parent,
                    archiveId = archiveId,
                    expectedManifest = expectedManifest,
                    usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                    extractArchive = { tmp ->
                        File(tmp, "runtime").mkdirs()
                        File(tmp, "runtime/partial.py").writeText("half")
                        throw IOException("simulated interrupted extract")
                    },
                )
            fail("Expected IOException")
        } catch (_: IOException) {
            // expected
        }

        assertNull("Legacy unverified dir must never be returned", returned)
        assertTrue(legacyRoot.isDirectory)
        assertEquals("print('legacy')\n", File(legacyRoot, "runtime/boot.py").readText())
        assertNoStagingDirs(parent)
        assertStateFilesUnchanged(state)
    }

    @Test
    fun legacyDirWithEnoughSpaceStagesVerifiesSwapsAndPreservesHome() {
        val parent = temp.newFolder("runtime")
        val noBackup = temp.newFolder("no-backup")
        val state = seedStateFiles(noBackup)
        val legacyRoot = File(parent, archiveId).apply { mkdirs() }
        writeRuntimeFiles(legacyRoot, files = coreContents(bootContent = "print('legacy')\n"))
        File(legacyRoot, RuntimeIntegrity.READY_NAME).writeText("")
        val freshFiles =
            coreContents(
                bootContent = "print('fresh')\n",
                extraFiles = mapOf("deps/pkg.py" to "OK = True\n"),
            )
        val expectedManifest = buildManifest(files = freshFiles)
        val legacyPresentDuringExtract = AtomicBoolean(false)

        val swapped =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp ->
                    legacyPresentDuringExtract.set(legacyRoot.isDirectory)
                    writeRuntimeFiles(tmp, files = freshFiles)
                },
            )

        assertTrue("Legacy root must stay intact until staged tree is verified", legacyPresentDuringExtract.get())
        assertEquals(legacyRoot.canonicalFile, swapped.canonicalFile)
        assertEquals("print('fresh')\n", File(swapped, "runtime/boot.py").readText())
        assertEquals("OK = True\n", File(swapped, "deps/pkg.py").readText())
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, swapped, archiveId, expectedManifest))
        assertNoStagingDirs(parent)
        assertStateFilesUnchanged(state)
    }

    @Test
    fun swapRollbackRestoresPreviousRootWhenPromotingStagingFails() {
        val parent = temp.newFolder("runtime")
        val legacyRoot = File(parent, archiveId).apply { mkdirs() }
        writeRuntimeFiles(legacyRoot, files = coreContents(bootContent = "print('legacy')\n"))
        File(legacyRoot, RuntimeIntegrity.READY_NAME).writeText("")
        val freshFiles = coreContents(bootContent = "print('fresh')\n")
        val expectedManifest = buildManifest(files = freshFiles)
        val moveCalls = AtomicInteger(0)

        try {
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = freshFiles) },
                moveDirectory = { source, target ->
                    val call = moveCalls.incrementAndGet()
                    if (call == 2) {
                        throw IOException("simulated swap failure")
                    }
                    Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                },
            )
            fail("Expected simulated swap failure")
        } catch (_: IOException) {
            // expected
        }

        assertEquals("Expected backup move, failing swap move, and rollback move", 3, moveCalls.get())
        assertTrue(legacyRoot.isDirectory)
        assertEquals("print('legacy')\n", File(legacyRoot, "runtime/boot.py").readText())
        assertNoStagingDirs(parent)
    }

    @Test
    fun swapRollbackDoubleFailurePreservesBackupAndAddsSuppressedException() {
        val parent = temp.newFolder("runtime-rollback-double-failure")
        val legacyRoot = File(parent, archiveId).apply { mkdirs() }
        writeRuntimeFiles(legacyRoot, files = coreContents(bootContent = "print('legacy')\n"))
        File(legacyRoot, RuntimeIntegrity.READY_NAME).writeText("")
        val freshFiles = coreContents(bootContent = "print('fresh')\n")
        val expectedManifest = buildManifest(files = freshFiles)
        val moveCalls = AtomicInteger(0)
        var backupDir: File? = null

        var caught: IOException? = null
        try {
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = freshFiles) },
                moveDirectory = { source, target ->
                    when (moveCalls.incrementAndGet()) {
                        1 -> {
                            backupDir = target
                            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        }
                        2 -> throw IOException("simulated swap failure")
                        else -> throw IOException("simulated rollback failure")
                    }
                },
            )
            fail("Expected simulated swap failure")
        } catch (err: IOException) {
            caught = err
        }

        val failure = requireNotNull(caught)
        assertEquals(3, moveCalls.get())
        assertEquals("simulated swap failure", failure.message)
        assertEquals(1, failure.suppressed.size)
        assertEquals("simulated rollback failure", failure.suppressed[0].message)
        val preserved = requireNotNull(backupDir)
        assertTrue(preserved.isDirectory)
        assertEquals("print('legacy')\n", File(preserved, "runtime/boot.py").readText())
        assertFalse(legacyRoot.exists())
        val preservedTmp =
            parent
                .listFiles()
                .orEmpty()
                .filter { it.name.startsWith("unpack-") }
        assertEquals(1, preservedTmp.size)
        // Re-entrant recovery promotes the preserved verified copy even with zero free space.
        val recovered =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { 0L },
                extractArchive = { fail("must not re-extract when a verified staging dir exists") },
            )
        assertEquals(legacyRoot.canonicalFile, recovered.canonicalFile)
        assertEquals("print('fresh')\n", File(recovered, "runtime/boot.py").readText())
        assertNoStagingDirs(parent)
    }

    @Test
    fun interruptedBetweenRenamesRecoversVerifiedStagingUnderZeroFreeSpace() {
        val parent = temp.newFolder("runtime-interrupted-renames")
        val homeDir = File(parent, "hermes-home").apply { mkdirs() }
        val userData = File(homeDir, "notes.txt").apply { writeText("keep-me") }
        val backupDir = File(parent, "corrupt-11111111-1111-1111-1111-111111111111").apply { mkdirs() }
        writeRuntimeFiles(backupDir, files = coreContents(bootContent = "print('legacy')\n"))
        File(backupDir, RuntimeIntegrity.READY_NAME).writeText("")

        val freshFiles = coreContents(bootContent = "print('fresh')\n")
        val expectedManifest = buildManifest(files = freshFiles)
        val stagedDir = File(parent, "unpack-22222222-2222-2222-2222-222222222222").apply { mkdirs() }
        writeRuntimeFiles(stagedDir, files = freshFiles)
        File(stagedDir, RuntimeIntegrity.MANIFEST_NAME).writeText(expectedManifest)
        File(stagedDir, RuntimeIntegrity.READY_NAME).writeText("")

        val recovered =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { 0L },
                extractArchive = { fail("must not re-extract when verified unpack-* exists") },
            )
        assertEquals(File(parent, archiveId).canonicalFile, recovered.canonicalFile)
        assertEquals("print('fresh')\n", File(recovered, "runtime/boot.py").readText())
        assertEquals("keep-me", userData.readText())
        assertNoStagingDirs(parent)
    }

    @Test
    fun unverifiedStagingCandidateIsNeverPromotedOrExecuted() {
        val parent = temp.newFolder("runtime-unverified-staging")
        val files = coreContents(bootContent = "print('expected')\n")
        val expectedManifest = buildManifest(files = files)
        val tamperedDir = File(parent, "unpack-33333333-3333-3333-3333-333333333333").apply { mkdirs() }
        writeRuntimeFiles(tamperedDir, files = coreContents(bootContent = "print('tampered')\n"))
        File(tamperedDir, RuntimeIntegrity.MANIFEST_NAME).writeText(expectedManifest)
        File(tamperedDir, RuntimeIntegrity.READY_NAME).writeText("")

        try {
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { 0L },
                extractArchive = { fail("must fail with NoSpace before extracting") },
            )
            fail("Expected NoSpace")
        } catch (_: RuntimeIntegrity.NoSpace) {
            // expected
        }
        assertFalse(File(parent, archiveId).exists())
        assertNoStagingDirs(parent)
    }

    @Test
    fun danglingSymlinkOrRegularFileAtRootIsRejectedAndReplaced() {
        val files = coreContents()
        val expectedManifest = buildManifest(files = files)

        // Regular file at root must fail verification and be replaced cleanly.
        val fileParent = temp.newFolder("runtime-file-root")
        val fileRoot = File(fileParent, archiveId).apply { writeText("not-a-directory\n") }
        assertFalse(RuntimeIntegrity.verifyInstalled(fileParent, fileRoot, archiveId, expectedManifest))
        val replacedFileRoot =
            RuntimeIntegrity.ensureRuntime(
                parent = fileParent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files) },
            )
        assertTrue(replacedFileRoot.isDirectory)
        assertFalse(Files.isSymbolicLink(replacedFileRoot.toPath()))
        assertTrue(RuntimeIntegrity.verifyInstalled(fileParent, replacedFileRoot, archiveId, expectedManifest))
        assertNoStagingDirs(fileParent)

        // Dangling symlink at root must fail verification and be replaced without touching target.
        val linkParent = temp.newFolder("runtime-dangling-root")
        val missingTarget = File(linkParent, "missing-target")
        val linkRoot = File(linkParent, archiveId)
        if (!tryCreateSymlink(linkRoot, missingTarget)) return
        assertTrue(Files.isSymbolicLink(linkRoot.toPath()))
        assertFalse(RuntimeIntegrity.verifyInstalled(linkParent, linkRoot, archiveId, expectedManifest))
        val replacedLinkRoot =
            RuntimeIntegrity.ensureRuntime(
                parent = linkParent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files) },
            )
        assertTrue(replacedLinkRoot.isDirectory)
        assertFalse(Files.isSymbolicLink(replacedLinkRoot.toPath()))
        assertTrue(RuntimeIntegrity.verifyInstalled(linkParent, replacedLinkRoot, archiveId, expectedManifest))
        assertFalse(missingTarget.exists())
        assertNoStagingDirs(linkParent)
    }

    @Test
    fun tamperedFileWrongSizeMissingFileExtraFileAndBadStagingFailVerification() {
        val parent = temp.newFolder("runtime")
        val noBackup = temp.newFolder("no-backup")
        val state = seedStateFiles(noBackup)
        val files = coreContents(bootContent = "print('clean-1')\n", extraFiles = mapOf("deps/mod.py" to "X = 1\n"))
        val expectedManifest = buildManifest(files = files)

        val root =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files) },
            )
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest))

        // Tampered non-core file (same length!) must fail full manifest check.
        val modFile = File(root, "deps/mod.py")
        modFile.writeText("X = 2\n")
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest))
        modFile.writeText("X = 1\n")
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest))

        // Wrong size on file must fail verification.
        val bootFile = File(root, "runtime/boot.py")
        val bootOriginal = bootFile.readText()
        bootFile.writeText("$bootOriginal# extra\n")
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest))
        bootFile.writeText(bootOriginal)

        // Missing file must fail verification.
        assertTrue(modFile.delete())
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest))
        modFile.writeText("X = 1\n")

        // Unexpected extra file inside root must fail verification.
        val extra = File(root, "deps/shadow.py").apply { writeText("evil") }
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest))
        assertTrue(extra.delete())

        // Local truncated manifest (even with matching core hashes) must not pass against full APK manifest.
        val localManifest = File(root, RuntimeIntegrity.MANIFEST_NAME)
        val savedLocal = localManifest.readText()
        val legacyLocalLines =
            savedLocal
                .trimEnd('\n')
                .lines()
                .filterNot { it.endsWith(" deps/mod.py") }
                .joinToString("\n") + "\n"
        assertNotNull(RuntimeIntegrity.parseManifest(legacyLocalLines, archiveId))
        localManifest.writeText(legacyLocalLines)
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, expectedManifest))
        localManifest.writeText(savedLocal)

        // Bad staging tree during re-extract must abort before replacing existing root.
        val stagingBad = temp.newFolder("staging-bad")
        writeRuntimeFiles(stagingBad, files = files)
        File(stagingBad, "deps/mod.py").writeText("X = 9\n")
        assertFalse(RuntimeIntegrity.verifyStagingTree(stagingBad, archiveId, expectedManifest))
        assertStateFilesUnchanged(state)

        // Corrupt installed root recovers cleanly on next ensureRuntime.
        File(root, "runtime/boot.py").writeText("corrupted")
        val recovered =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files) },
            )
        assertEquals(bootOriginal, File(recovered, "runtime/boot.py").readText())
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, recovered, archiveId, expectedManifest))
        assertStateFilesUnchanged(state)
    }

    @Test
    fun wrongArchiveIdCorruptManifestAndUnsafeSymlinkManifestsAreRejected() {
        val parent = temp.newFolder("runtime")
        val files = coreContents()
        val validManifest = buildManifest(files = files)
        val wrongId = "guest-${"b".repeat(64)}"
        val escapeFile = File(parent, "escape.txt").apply { writeText("do-not-touch\n") }
        val escapeHash = sha256Text("do-not-touch\n")

        assertNotNull(RuntimeIntegrity.parseManifest(validManifest, archiveId))
        assertNull(RuntimeIntegrity.parseManifest(validManifest, wrongId))
        assertNull(RuntimeIntegrity.parseManifest(validManifest.removeSuffix("\n"), archiveId))
        assertNull(RuntimeIntegrity.parseManifest("archive-id $archiveId", archiveId))
        assertNull(RuntimeIntegrity.parseManifest(validManifest.replace('\n', '\r'), archiveId))
        assertNull(RuntimeIntegrity.parseManifest("$validManifest\n", archiveId))
        assertNull(RuntimeIntegrity.parseManifest("not-a-header\n", archiveId))
        assertNull(RuntimeIntegrity.parseManifest("archive-id $archiveId\n", archiveId))
        assertNull(RuntimeIntegrity.parseManifest("$validManifest$escapeHash  ../escape.txt\n", archiveId))

        val withoutBoot =
            validManifest
                .trimEnd('\n')
                .lines()
                .filterNot { it.endsWith(" runtime/boot.py") }
                .joinToString("\n") + "\n"
        assertNull(RuntimeIntegrity.parseManifest(withoutBoot, archiveId))

        val bootLine = validManifest.trimEnd('\n').lines().first { it.endsWith(" runtime/boot.py") }
        assertNull(RuntimeIntegrity.parseManifest("$validManifest$bootLine\n", archiveId))

        val unsorted =
            listOf(
                "archive-id $archiveId",
                "F ${sha256Text("b")} 1 z/b.py",
                "F ${sha256Text("a")} 1 a/a.py",
            ).joinToString("\n") + "\n"
        assertNull(RuntimeIntegrity.parseManifest(unsorted, archiveId))

        fun entryPath(line: String): String =
            if (line.startsWith("F ")) {
                val sp2 = line.indexOf(' ', startIndex = 2)
                val sp3 = line.indexOf(' ', startIndex = sp2 + 1)
                line.substring(sp3 + 1)
            } else {
                val sp2 = line.indexOf(' ', startIndex = 2)
                line.substring(sp2 + 1)
            }

        for (badEntry in listOf(
            "F $escapeHash 13 ../escape.txt",
            "F $escapeHash 13 ..\\escape.txt",
            "F $escapeHash 13 /etc/passwd",
            "F $escapeHash 01 runtime/extra.py",
            "L ../../../../escape.txt usr/local/bin/badlink",
            "L /etc/passwd usr/local/bin/badlink",
            "L bad target usr/local/bin/badlink",
            "L python3.14-other usr/local/bin/python3",
        )) {
            val base =
                if (badEntry.endsWith(" usr/local/bin/python3")) {
                    buildManifest(files = files, includeRegularPython3 = false)
                } else {
                    validManifest
                }
            val baseLines = base.trimEnd('\n').lines()
            val sortedEntries = (baseLines.drop(1) + badEntry).sortedBy(::entryPath)
            val candidate = (listOf(baseLines.first()) + sortedEntries).joinToString("\n") + "\n"
            assertNull(
                "Expected manifest rejection for $badEntry",
                RuntimeIntegrity.parseManifest(candidate, archiveId),
            )
        }

        val badStream = ByteArrayInputStream(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        assertNull(RuntimeIntegrity.readBoundedUtf8(badStream, 1024L))
        val oversizedStream = ByteArrayInputStream(ByteArray(32) { 'a'.code.toByte() })
        assertNull(RuntimeIntegrity.readBoundedUtf8(oversizedStream, 16L))

        val root =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = validManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files) },
            )
        try {
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = validManifest.replace("archive-id $archiveId", "archive-id $wrongId"),
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { fail("Should reject wrong archive-id before extracting") },
            )
            fail("Expected IllegalArgumentException for wrong archive-id")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, root, archiveId, validManifest))
        assertEquals("do-not-touch\n", escapeFile.readText())
    }

    @Test
    fun symlinkValidationAcceptsPinnedOciLinkAndRejectsWrongTargetOrReplacement() {
        val parent = temp.newFolder("runtime-symlink")
        val escapeFile = File(parent, "escape.txt").apply { writeText("do-not-touch\n") }
        val tmpCheck = File(parent, "probe").apply { mkdirs() }
        val supportsSymlinks = writeRuntimeFiles(tmpCheck, python3AsSymlink = true)
        RuntimeIntegrity.removeTree(tmpCheck)
        if (!supportsSymlinks) return

        val files = coreContents()
        val symlinkManifest = buildManifest(files = files, symlinks = mapOf("usr/local/bin/python3" to "python3.14"))
        val symlinkRoot =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = symlinkManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files, python3AsSymlink = true) },
            )
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, symlinkRoot, archiveId, symlinkManifest))

        // Repointing python3 symlink to escape target must fail verification.
        val python3Link = File(symlinkRoot, "usr/local/bin/python3")
        assertTrue(Files.isSymbolicLink(python3Link.toPath()))
        assertTrue(python3Link.delete())
        assertTrue(tryCreateSymlink(python3Link, escapeFile))
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, symlinkRoot, archiveId, symlinkManifest))

        // Replacing a manifest regular file with a symlink must fail verification and recover.
        val bootFile = File(symlinkRoot, "runtime/boot.py")
        val backupBoot = File(temp.root, "boot-backup.py").apply { writeText(bootFile.readText()) }
        assertTrue(bootFile.delete())
        assertTrue(tryCreateSymlink(bootFile, backupBoot))
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, symlinkRoot, archiveId, symlinkManifest))

        RuntimeIntegrity.ensureRuntime(
            parent = parent,
            archiveId = archiveId,
            expectedManifest = symlinkManifest,
            usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
            extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files, python3AsSymlink = true) },
        )
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, symlinkRoot, archiveId, symlinkManifest))
        assertFalse(Files.isSymbolicLink(File(symlinkRoot, "runtime/boot.py").toPath()))
        assertEquals("do-not-touch\n", escapeFile.readText())
        assertTrue(backupBoot.isFile)
    }

    @Test
    fun cleansLeftoverUnpackAndCorruptDirsWithoutTouchingUnrelatedDirs() {
        val parent = temp.newFolder("runtime")
        val files = coreContents()
        val expectedManifest = buildManifest(files = files)
        val staleUnpack = File(parent, "unpack-${UUID.randomUUID()}").apply { mkdirs() }
        File(staleUnpack, "partial.tmp").writeText("half")
        val staleCorrupt = File(parent, "corrupt-${UUID.randomUUID()}").apply { mkdirs() }
        File(staleCorrupt, "bad.bin").writeText("bad")
        val nonUuidUnpack = File(parent, "unpack-keep").apply { mkdirs() }
        val nonUuidCorrupt = File(parent, "corrupt-keep").apply { mkdirs() }
        val otherGuest = File(parent, "guest-${"c".repeat(64)}").apply { mkdirs() }
        val unrelated = File(parent, "keep-me").apply { mkdirs() }

        RuntimeIntegrity.ensureRuntime(
            parent = parent,
            archiveId = archiveId,
            expectedManifest = expectedManifest,
            usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
            extractArchive = { tmp -> writeRuntimeFiles(tmp, files = files) },
        )

        assertFalse(staleUnpack.exists())
        assertFalse(staleCorrupt.exists())
        assertTrue(nonUuidUnpack.isDirectory)
        assertTrue(nonUuidCorrupt.isDirectory)
        assertTrue(otherGuest.isDirectory)
        assertTrue(unrelated.isDirectory)
    }

    @Test
    fun noSpaceThrowsCleanlyAndPreservesExistingState() {
        val parent = temp.newFolder("runtime")
        val noBackup = temp.newFolder("no-backup")
        val state = seedStateFiles(noBackup)
        val expectedManifest = buildManifest()
        val extractCalled = AtomicInteger(0)

        try {
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                expectedManifest = expectedManifest,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES - 1L },
                extractArchive = {
                    extractCalled.incrementAndGet()
                    writeRuntimeFiles(it)
                },
            )
            fail("Expected RuntimeIntegrity.NoSpace")
        } catch (_: RuntimeIntegrity.NoSpace) {
            // expected
        }

        assertEquals(0, extractCalled.get())
        assertTrue(parent.listFiles().orEmpty().none { it.name.startsWith("unpack-") })
        assertStateFilesUnchanged(state)
    }

    @Test
    fun toolHostsIsolatesDynamicHostsOutsideGuestRootAndPreservesIndex() {
        val noBackup = temp.newFolder("no-backup")
        val guest = temp.newFolder("guest-old")
        val guestHosts =
            File(guest, "etc/hosts").apply {
                parentFile?.mkdirs()
                writeText("# immutable-guest-hosts\n")
            }
        val toolHosts =
            ToolHosts(
                noBackupDir = noBackup,
                lookup = { listOf(InetAddress.getByName("93.184.216.34")) },
                validateHost = { host -> host.matches(Regex("[a-z0-9.-]{1,253}")) },
            )

        val dynamicFile = toolHosts.dynamicHostsFile()
        val expectedHostsFile = File(noBackup, "${ToolHosts.STATE_DIR_NAME}/${ToolHosts.HOSTS_FILE_NAME}")
        assertEquals(expectedHostsFile.canonicalFile, dynamicFile.canonicalFile)
        assertEquals(ToolHosts.DEFAULT_HOSTS, dynamicFile.readText())

        toolHosts.refresh(guest, setOf(AccountProvider.Nous))
        val afterRefresh = dynamicFile.readText()
        assertTrue(afterRefresh.contains("# account nous\n"))
        assertTrue(afterRefresh.contains("93.184.216.34 portal.nousresearch.com\n"))
        assertEquals("# immutable-guest-hosts\n", guestHosts.readText())

        toolHosts.update("docs", "mcp.example.com")
        val afterUpdate = dynamicFile.readText()
        assertTrue(afterUpdate.contains("# account nous\n"))
        assertTrue(afterUpdate.contains("93.184.216.34 mcp.example.com\n"))
        assertEquals("# immutable-guest-hosts\n", guestHosts.readText())
        val indexFile = File(noBackup, ToolHosts.HOSTS_INDEX_FILE)
        assertEquals("mcp.example.com", JSONObject(indexFile.readText()).getString("docs"))

        // Failed second beforeWrite rolls back runtime-state/hosts and leaves tool-hosts.json intact.
        val calls = AtomicInteger(0)
        try {
            toolHosts.update("other", "other.example.com") {
                if (calls.incrementAndGet() == 2) throw IllegalStateException("simulated abort")
            }
            fail("Expected simulated abort")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(afterUpdate, dynamicFile.readText())
        assertFalse(JSONObject(indexFile.readText()).has("other"))

        // Simulated runtime upgrade: new guest has no etc/hosts and tool-hosts.json survives.
        val upgradedGuest = temp.newFolder("guest-new")
        toolHosts.refresh(upgradedGuest, emptySet())
        val afterUpgrade = dynamicFile.readText()
        assertTrue(afterUpgrade.contains("93.184.216.34 mcp.example.com\n"))
        assertFalse(afterUpgrade.contains("# account nous\n"))
        assertEquals("mcp.example.com", JSONObject(indexFile.readText()).getString("docs"))
        assertFalse(File(upgradedGuest, "etc/hosts").exists())

        // Symlink planted at runtime-state/hosts must fail closed without touching its target.
        val externalTarget = temp.newFile("external-hosts.txt").apply { writeText("keep-external\n") }
        assertTrue(dynamicFile.delete())
        if (tryCreateSymlink(dynamicFile, externalTarget)) {
            try {
                toolHosts.dynamicHostsFile()
                fail("Expected symlink rejection")
            } catch (_: IllegalStateException) {
                // expected
            }
            assertEquals("keep-external\n", externalTarget.readText())
        }
    }
}
