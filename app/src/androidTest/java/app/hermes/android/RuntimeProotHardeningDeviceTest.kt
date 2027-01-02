package app.hermes.android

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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.UUID

/** Verifies PRoot integrity manifest, dynamic hosts isolation, and quarantine recovery on API 34+. */
@RunWith(AndroidJUnit4::class)
class RuntimeProotHardeningDeviceTest {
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
                val magic1 = out1.inputStream().use { input -> ByteArray(2).also { input.read(it) } }
                assertEquals('P'.code.toByte(), magic1[0])
                assertEquals('K'.code.toByte(), magic1[1])

                val runtimeParent = File(isolatedFiles, "runtime")
                val guest = File(runtimeParent, archiveId)
                val manifest = File(guest, RuntimeIntegrity.MANIFEST_NAME)
                assertTrue(manifest.isFile)
                assertTrue(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId))
                val manifestLines = manifest.readLines()
                assertEquals("archive-id $archiveId", manifestLines.first())
                val manifestPaths = manifestLines.drop(1).map { it.substringAfter("  ") }
                assertTrue(manifestPaths.containsAll(RuntimeIntegrity.REQUIRED_CORE_FILES))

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

                // Seed leftover staging dirs and corrupt boot.py before second invocation.
                val staleUnpack = File(runtimeParent, "unpack-${UUID.randomUUID()}").apply { mkdirs() }
                val staleCorrupt = File(runtimeParent, "corrupt-${UUID.randomUUID()}").apply { mkdirs() }
                val bootFile = File(guest, "runtime/boot.py")
                val originalBootHash = RuntimeIntegrity.sha256Hex(bootFile)
                bootFile.appendText("\n# corrupted-by-test\n")
                assertFalse(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId))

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
                assertTrue(RuntimeIntegrity.verifyInstalled(runtimeParent, guest, archiveId))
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
