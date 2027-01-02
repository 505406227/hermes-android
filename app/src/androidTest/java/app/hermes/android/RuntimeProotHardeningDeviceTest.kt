package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.RuntimeIntegrity
import app.hermes.android.gateway.RuntimeWorker
import app.hermes.android.gateway.ToolHosts
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Verifies PRoot manifest integrity, live /etc/hosts and /tmp bind-mount isolation, and recovery on API 34+. */
@RunWith(AndroidJUnit4::class)
class RuntimeProotHardeningDeviceTest {
    private fun readHostsAndWriteTmpInsideProot(
        target: Context,
        guest: File,
        homeDir: File,
        cacheDir: File,
        guestTmp: File,
        hostsFile: File,
        probeName: String,
        probeContent: String,
    ): String {
        val lib = target.applicationInfo.nativeLibraryDir
        val builder =
            ProcessBuilder(
                "$lib/libproot.so",
                "-r",
                guest.absolutePath,
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                homeDir.absolutePath + ":/home/phone",
                "-b",
                hostsFile.absolutePath + ":/etc/hosts",
                "-b",
                guestTmp.absolutePath + ":/tmp",
                "-w",
                "/runtime",
                "/usr/local/bin/python3",
                "-I",
                "-B",
                "-S",
                "-u",
                "-X",
                "utf8",
                "-c",
                "import os, sys, tempfile; " +
                    "assert tempfile.gettempdir() == '/tmp', tempfile.gettempdir(); " +
                    "p = os.path.join(tempfile.gettempdir(), sys.argv[1]); " +
                    "open(p, 'w', encoding='utf-8').write(sys.argv[2]); " +
                    "sys.stdout.write(open('/etc/hosts', encoding='utf-8').read())",
                probeName,
                probeContent,
            )
        builder.directory(guest)
        builder.redirectErrorStream(false)
        builder.environment().apply {
            clear()
            put("PROOT_LOADER", "$lib/libloader.so")
            put("PROOT_TMP_DIR", cacheDir.absolutePath)
            put("TMPDIR", "/tmp")
            put("LD_LIBRARY_PATH", lib)
            put("LD_PRELOAD", "$lib/libtalloc.so")
            put("PATH", "/usr/local/bin:/usr/bin:/bin")
            put("HOME", "/home/phone")
            put("LANG", "C.UTF-8")
        }
        val process = builder.start()
        try {
            val stderrRef = AtomicReference("")
            val stderrReader =
                thread(isDaemon = true, name = "ProotHostsStderr") {
                    runCatching { stderrRef.set(process.errorStream.bufferedReader().use { it.readText() }) }
                }
            val stdoutText = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            check(process.waitFor(30, TimeUnit.SECONDS)) { "Timed out reading /etc/hosts in PRoot" }
            stderrReader.join(5_000L)
            check(process.exitValue() == 0) {
                "Reading /etc/hosts in PRoot failed (${process.exitValue()}): ${stderrRef.get()}"
            }
            return stdoutText
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    @Test
    fun packagedRuntimeSeparatesDynamicHostsAndRecoversFromCorruption() =
        runBlocking {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val isolated = Files.createTempDirectory(target.cacheDir.toPath(), "rt-proot-hardening-").toFile()
            val isolatedFiles = File(isolated, "files").apply { mkdirs() }
            val isolatedNoBackup = File(isolated, "no_backup").apply { mkdirs() }
            val isolatedCache = File(isolated, "cache").apply { mkdirs() }
            val context =
                object : ContextWrapper(target) {
                    override fun getFilesDir(): File = isolatedFiles

                    override fun getNoBackupFilesDir(): File = isolatedNoBackup

                    override fun getCacheDir(): File = isolatedCache
                }

            val digest =
                target.assets
                    .open("runtime.sha256")
                    .bufferedReader()
                    .use { it.readText().trim() }
            val archiveId = "guest-$digest"
            val expectedManifest =
                target.assets.open("runtime-manifest.sha256").use { input ->
                    RuntimeIntegrity.readBoundedUtf8(input, RuntimeIntegrity.MAX_MANIFEST_BYTES)
                }
            assertNotNull("Expected packaged assets/runtime-manifest.sha256", expectedManifest)
            val manifestText = requireNotNull(expectedManifest)
            val parsedManifest = RuntimeIntegrity.parseManifest(manifestText, archiveId)
            assertNotNull("Expected valid build-time runtime manifest for $archiveId", parsedManifest)

            val homeDir = File(isolatedNoBackup, "hermes-home").apply { mkdirs() }
            val sentinelFile = File(homeDir, "legacy-sentinel.txt").apply { writeText("preserve-legacy-home\n") }
            val indexFile =
                File(isolatedNoBackup, ToolHosts.HOSTS_INDEX_FILE).apply {
                    writeText("""{"docs":"mcp.example.com"}""")
                }
            val worker = RuntimeWorker(context)
            try {
                val id1 = "1".repeat(32)
                File(isolatedCache, "office-$id1.json").writeText(
                    """{"format":"docx","title":"Check 1","paragraphs":["Hardening pass 1"]}""",
                )
                worker.convertDocument(id1)
                val out1 = File(isolatedCache, "office-$id1.bin")
                assertTrue("Expected non-empty OOXML output on initial run", out1.length() > 100L)
                val magic1 = out1.inputStream().use { input -> input.readNBytes(2) }
                assertEquals('P'.code.toByte(), magic1[0])
                assertEquals('K'.code.toByte(), magic1[1])

                val runtimeParent = File(isolatedFiles, "runtime")
                val guest = File(runtimeParent, archiveId)
                val manifest = File(guest, RuntimeIntegrity.MANIFEST_NAME)
                assertTrue(manifest.isFile)
                assertTrue(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId, manifestText))
                assertEquals(requireNotNull(parsedManifest).canonicalText, manifest.readText(Charsets.UTF_8))
                assertTrue(parsedManifest.entries.keys.containsAll(RuntimeIntegrity.REQUIRED_CORE_FILES))

                val dynamicHosts = ToolHosts(context).dynamicHostsFile()
                assertTrue(dynamicHosts.canonicalPath.startsWith(isolatedNoBackup.canonicalPath + File.separator))
                assertFalse(dynamicHosts.canonicalPath.startsWith(guest.canonicalPath + File.separator))
                assertEquals(ToolHosts.DEFAULT_HOSTS, dynamicHosts.readText())

                val guestHosts = File(guest, "etc/hosts")
                assertTrue(guestHosts.isFile)
                val originalGuestHosts = guestHosts.readText()
                val scopedToolHosts =
                    ToolHosts(
                        noBackupDir = isolatedNoBackup,
                        lookup = { listOf(InetAddress.getByName("93.184.216.34")) },
                        validateHost = { true },
                    )
                scopedToolHosts.refresh(guest, setOf(AccountProvider.Nous))
                val updatedHosts = dynamicHosts.readText()
                assertTrue(updatedHosts.contains("# account nous\n"))
                assertTrue(updatedHosts.contains("93.184.216.34 mcp.example.com\n"))
                assertEquals(originalGuestHosts, guestHosts.readText())

                val guestTmp = worker.guestTempDir()
                assertEquals(File(isolatedCache.canonicalFile, "gt").canonicalFile, guestTmp.canonicalFile)
                assertFalse(Files.isSymbolicLink(guestTmp.toPath()))
                assertTrue(guestTmp.isDirectory)
                assertEquals(
                    "rwx------",
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(guestTmp.toPath())),
                )

                // Verify live PRoot reads the isolated dynamic hosts file at /etc/hosts and writes /tmp to cache/gt.
                val probeBefore = "rt-tmp-before.txt"
                val probeContent = "tmp-probe-ok\n"
                val liveHostsBefore =
                    readHostsAndWriteTmpInsideProot(
                        target = target,
                        guest = guest,
                        homeDir = homeDir,
                        cacheDir = isolatedCache,
                        guestTmp = guestTmp,
                        hostsFile = dynamicHosts,
                        probeName = probeBefore,
                        probeContent = probeContent,
                    )
                assertEquals(updatedHosts, liveHostsBefore)
                assertTrue(liveHostsBefore.contains("# account nous\n"))
                assertTrue(liveHostsBefore.contains("93.184.216.34 mcp.example.com\n"))
                assertEquals(probeContent, File(guestTmp, probeBefore).readText(Charsets.UTF_8))
                assertFalse(File(guest, "tmp/$probeBefore").exists())
                assertTrue(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId, manifestText))

                // Seed leftover staging dirs and corrupt boot.py before second invocation.
                val staleUnpack = File(runtimeParent, "unpack-${UUID.randomUUID()}").apply { mkdirs() }
                val staleCorrupt = File(runtimeParent, "corrupt-${UUID.randomUUID()}").apply { mkdirs() }
                val bootFile = File(guest, "runtime/boot.py")
                val originalBootHash = RuntimeIntegrity.sha256Hex(bootFile)
                bootFile.appendText("\n# corrupted-by-test\n")
                assertFalse(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId, manifestText))

                val id2 = "2".repeat(32)
                File(isolatedCache, "office-$id2.json").writeText(
                    """{"format":"docx","title":"Check 2","paragraphs":["Hardening pass 2"]}""",
                )
                worker.convertDocument(id2)
                val out2 = File(isolatedCache, "office-$id2.bin")
                assertTrue("Expected non-empty OOXML output after recovery", out2.length() > 100L)
                val out2Head = out2.inputStream().use { it.readNBytes(2) }
                assertEquals('P'.code.toByte(), out2Head[0])
                assertEquals('K'.code.toByte(), out2Head[1])

                assertEquals(originalBootHash, RuntimeIntegrity.sha256Hex(File(guest, "runtime/boot.py")))
                assertTrue(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId, manifestText))
                assertFalse(staleUnpack.exists())
                assertFalse(staleCorrupt.exists())
                assertTrue(
                    runtimeParent
                        .listFiles()
                        .orEmpty()
                        .none { it.name.startsWith("unpack-") || it.name.startsWith("corrupt-") },
                )
                assertEquals("preserve-legacy-home\n", sentinelFile.readText())
                assertEquals("""{"docs":"mcp.example.com"}""", indexFile.readText())
                assertEquals(updatedHosts, dynamicHosts.readText())
                assertEquals(originalGuestHosts, File(guest, "etc/hosts").readText())
                val probeAfter = "rt-tmp-after.txt"
                val liveHostsAfter =
                    readHostsAndWriteTmpInsideProot(
                        target = target,
                        guest = guest,
                        homeDir = homeDir,
                        cacheDir = isolatedCache,
                        guestTmp = guestTmp,
                        hostsFile = dynamicHosts,
                        probeName = probeAfter,
                        probeContent = probeContent,
                    )
                assertEquals(updatedHosts, liveHostsAfter)
                assertEquals(probeContent, File(guestTmp, probeAfter).readText(Charsets.UTF_8))
                assertFalse(File(guest, "tmp/$probeAfter").exists())
                assertTrue(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId, manifestText))
            } finally {
                worker.close()
                withTimeout(60_000L) { while (!worker.idle()) delay(200) }
                // Files.walk does not follow guest symlinks.
                Files.walk(isolated.toPath()).use { files ->
                    files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        }
}
