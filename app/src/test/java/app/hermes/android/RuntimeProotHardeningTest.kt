package app.hermes.android

import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.RuntimeIntegrity
import app.hermes.android.gateway.ToolHosts
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class RuntimeProotHardeningTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val archiveId = "guest-${"a".repeat(64)}"

    private fun writeCoreRuntime(
        dir: File,
        bootContent: String = "print('boot-ok')\n",
        python3AsSymlink: Boolean = false,
    ): Boolean {
        for (relPath in RuntimeIntegrity.REQUIRED_CORE_FILES) {
            val file = File(dir, relPath)
            file.parentFile?.mkdirs()
            val content =
                when (relPath) {
                    "runtime/boot.py" -> bootContent
                    "app/install-stamp.json" -> """{"baseVersion":"1.1.2"}"""
                    else -> "# $relPath\n"
                }
            file.writeText(content)
        }
        val python3 = File(dir, "usr/local/bin/python3")
        if (python3AsSymlink) {
            return tryCreateSymlink(python3, File("python3.14"))
        }
        python3.writeText("# usr/local/bin/python3\n")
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
        val extractions = AtomicInteger(0)
        val first =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp ->
                    extractions.incrementAndGet()
                    writeCoreRuntime(tmp)
                },
            )
        val manifest = File(first, RuntimeIntegrity.MANIFEST_NAME)
        assertTrue(manifest.isFile)
        assertTrue(File(first, RuntimeIntegrity.READY_NAME).isFile)
        val lines = manifest.readLines()
        assertEquals("archive-id $archiveId", lines.first())
        val entries = lines.drop(1)
        val paths = entries.map { it.substringAfter("  ") }
        assertEquals(paths.sorted(), paths)
        assertTrue(paths.containsAll(RuntimeIntegrity.REQUIRED_CORE_FILES))
        assertTrue("usr/local/bin/python3" in paths)
        for (line in entries) {
            val expectedHash = line.substringBefore("  ")
            val relPath = line.substringAfter("  ")
            assertEquals(expectedHash, RuntimeIntegrity.sha256Hex(File(first, relPath)))
        }

        val second =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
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
    fun corruptedCoreFileQuarantinesAndReextractsWhilePreservingState() {
        val parent = temp.newFolder("runtime")
        val noBackup = temp.newFolder("no-backup")
        val state = seedStateFiles(noBackup)
        val extractions = AtomicInteger(0)

        val root =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp ->
                    extractions.incrementAndGet()
                    writeCoreRuntime(tmp, bootContent = "print('clean-${extractions.get()}')\n")
                },
            )
        File(root, "runtime/boot.py").writeText("print('corrupted')\n")
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId))

        val recovered =
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                extractArchive = { tmp ->
                    extractions.incrementAndGet()
                    writeCoreRuntime(tmp, bootContent = "print('clean-${extractions.get()}')\n")
                },
            )
        assertEquals(2, extractions.get())
        assertEquals("print('clean-2')\n", File(recovered, "runtime/boot.py").readText())
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, recovered, archiveId))
        assertTrue(parent.listFiles().orEmpty().none { it.name.startsWith("corrupt-") })
        assertStateFilesUnchanged(state)
    }

    @Test
    fun missingManifestWrongArchiveIdOrMalformedEntriesQuarantineAndReextract() {
        val parent = temp.newFolder("runtime")
        val extractions = AtomicInteger(0)
        val extract: (File) -> Unit = { tmp ->
            extractions.incrementAndGet()
            writeCoreRuntime(tmp)
        }
        val root = RuntimeIntegrity.ensureRuntime(parent, archiveId, { RuntimeIntegrity.MIN_USABLE_BYTES }, extract)
        val manifest = File(root, RuntimeIntegrity.MANIFEST_NAME)
        val validManifest = manifest.readText()

        // Missing manifest triggers recovery.
        assertTrue(manifest.delete())
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId))
        RuntimeIntegrity.ensureRuntime(parent, archiveId, { RuntimeIntegrity.MIN_USABLE_BYTES }, extract)
        assertEquals(2, extractions.get())
        assertTrue(manifest.isFile)

        // Wrong archive-id triggers recovery.
        val wrongId = "guest-${"b".repeat(64)}"
        manifest.writeText(validManifest.replace("archive-id $archiveId", "archive-id $wrongId"))
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId))
        RuntimeIntegrity.ensureRuntime(parent, archiveId, { RuntimeIntegrity.MIN_USABLE_BYTES }, extract)
        assertEquals(3, extractions.get())

        // Missing required core entry triggers recovery.
        val withoutBoot = validManifest.lines().filterNot { it.endsWith("  runtime/boot.py") }.joinToString("\n") + "\n"
        manifest.writeText(withoutBoot)
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId))

        // Duplicate entry triggers recovery.
        val bootLine = validManifest.lines().first { it.endsWith("  runtime/boot.py") }
        manifest.writeText("$validManifest$bootLine\n")
        assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId))
    }

    @Test
    fun manifestPathTraversalAndSymlinkReplacementFailIntegrityCheck() {
        val parent = temp.newFolder("runtime")
        val escapeFile = File(parent, "escape.txt").apply { writeText("do-not-touch\n") }
        val escapeHash = RuntimeIntegrity.sha256Hex(escapeFile)
        val extractions = AtomicInteger(0)
        val extract: (File) -> Unit = { tmp ->
            extractions.incrementAndGet()
            writeCoreRuntime(tmp)
        }

        val root = RuntimeIntegrity.ensureRuntime(parent, archiveId, { RuntimeIntegrity.MIN_USABLE_BYTES }, extract)
        val manifest = File(root, RuntimeIntegrity.MANIFEST_NAME)
        val validManifest = manifest.readText()

        for (badPath in listOf("../escape.txt", "..\\escape.txt", "/etc/passwd")) {
            manifest.writeText("$validManifest$escapeHash  $badPath\n")
            assertFalse("Expected rejection for $badPath", RuntimeIntegrity.verifyInstalled(parent, root, archiveId))
        }

        manifest.writeText("$validManifest$escapeHash  ../escape.txt\n")
        RuntimeIntegrity.ensureRuntime(parent, archiveId, { RuntimeIntegrity.MIN_USABLE_BYTES }, extract)
        assertEquals(2, extractions.get())
        assertEquals("do-not-touch\n", escapeFile.readText())
        assertTrue(RuntimeIntegrity.verifyInstalled(parent, root, archiveId))

        // Replace verified core file with symlink when OS allows creating symlinks.
        val bootFile = File(root, "runtime/boot.py")
        val backupBoot = File(temp.root, "boot-backup.py").apply { writeText(bootFile.readText()) }
        if (bootFile.delete() && tryCreateSymlink(bootFile, backupBoot)) {
            assertFalse(RuntimeIntegrity.verifyInstalled(parent, root, archiveId))
            RuntimeIntegrity.ensureRuntime(parent, archiveId, { RuntimeIntegrity.MIN_USABLE_BYTES }, extract)
            assertEquals(3, extractions.get())
            assertFalse(Files.isSymbolicLink(File(root, "runtime/boot.py").toPath()))
            assertEquals("do-not-touch\n", escapeFile.readText())
            assertTrue(backupBoot.isFile)
        }

        // Validate real OCI layout: `usr/local/bin/python3` symlink pointing to `python3.14` is accepted,
        // while a symlink pointing elsewhere is rejected.
        val symlinkParent = temp.newFolder("runtime-symlink")
        val tmpCheck = File(symlinkParent, "probe").apply { mkdirs() }
        val supportsSymlinks = writeCoreRuntime(tmpCheck, python3AsSymlink = true)
        RuntimeIntegrity.removeTree(tmpCheck)
        if (supportsSymlinks) {
            val symlinkRoot =
                RuntimeIntegrity.ensureRuntime(
                    parent = symlinkParent,
                    archiveId = archiveId,
                    usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
                    extractArchive = { tmp -> writeCoreRuntime(tmp, python3AsSymlink = true) },
                )
            assertTrue(RuntimeIntegrity.verifyInstalled(symlinkParent, symlinkRoot, archiveId))
            val python3Link = File(symlinkRoot, "usr/local/bin/python3")
            assertTrue(Files.isSymbolicLink(python3Link.toPath()))
            assertTrue(python3Link.delete())
            assertTrue(tryCreateSymlink(python3Link, escapeFile))
            assertFalse(RuntimeIntegrity.verifyInstalled(symlinkParent, symlinkRoot, archiveId))
        }
    }

    @Test
    fun cleansLeftoverUnpackAndCorruptDirsWithoutTouchingUnrelatedDirs() {
        val parent = temp.newFolder("runtime")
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
            usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES },
            extractArchive = { tmp -> writeCoreRuntime(tmp) },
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
        val extractCalled = AtomicInteger(0)

        try {
            RuntimeIntegrity.ensureRuntime(
                parent = parent,
                archiveId = archiveId,
                usableSpaceBytes = { RuntimeIntegrity.MIN_USABLE_BYTES - 1L },
                extractArchive = {
                    extractCalled.incrementAndGet()
                    writeCoreRuntime(it)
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
