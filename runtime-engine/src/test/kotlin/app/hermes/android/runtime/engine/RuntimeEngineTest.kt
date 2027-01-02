package app.hermes.android.runtime.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class RuntimeEngineTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun hostsFileWriterEnsuresDefaultWritesValidatedEntriesAndRejectsInvalidInput() {
        val noBackup = temp.newFolder("no-backup")
        val initial = HostsFileWriter.ensureDynamicHostsFile(noBackup)
        assertEquals(HostsFileWriter.DEFAULT_HOSTS, initial.readText())
        assertEquals(
            File(noBackup.canonicalFile, "${HostsFileWriter.STATE_DIR_NAME}/${HostsFileWriter.HOSTS_FILE_NAME}"),
            initial,
        )

        val updated =
            HostsFileWriter.writeEntries(
                noBackupDir = noBackup,
                entries =
                    listOf(
                        "127.0.0.1" to "relay.internal.test",
                        "2001:db8::1" to "v6.example.test",
                    ),
                commentLines = listOf("account nous"),
            )
        val content = updated.readText()
        assertTrue(content.startsWith(HostsFileWriter.DEFAULT_HOSTS))
        assertTrue(content.contains("# account nous\n"))
        assertTrue(content.contains("127.0.0.1 relay.internal.test\n"))
        assertTrue(content.contains("2001:db8::1 v6.example.test\n"))

        // Empty existing file is restored to DEFAULT_HOSTS.
        updated.writeText("")
        assertEquals(HostsFileWriter.DEFAULT_HOSTS, HostsFileWriter.ensureDynamicHostsFile(noBackup).readText())

        assertTrue(HostsFileWriter.isValidIpLiteral("127.0.0.1"))
        assertTrue(HostsFileWriter.isValidIpLiteral("::1"))
        assertTrue(HostsFileWriter.isValidIpLiteral("::ffff:192.0.2.1"))
        assertFalse(HostsFileWriter.isValidIpLiteral("999.0.0.1"))
        assertFalse(HostsFileWriter.isValidIpLiteral("01.2.3.4"))
        assertFalse(HostsFileWriter.isValidIpLiteral("127.0.0.1\n1.2.3.4"))
        assertFalse(HostsFileWriter.isValidIpLiteral("fe80::1%eth0"))
        assertFalse(HostsFileWriter.isValidIpLiteral("example.com"))

        assertTrue(HostsFileWriter.isValidHostname("api.example.com"))
        assertFalse(HostsFileWriter.isValidHostname("https://api.example.com"))
        assertFalse(HostsFileWriter.isValidHostname("bad host"))
        assertFalse(HostsFileWriter.isValidHostname("-bad.example.com"))
        assertFalse(HostsFileWriter.isValidHostname("bad..example.com"))

        assertThrowsIllegal {
            HostsFileWriter.writeEntries(noBackup, listOf("not-an-ip" to "api.example.com"))
        }
        assertThrowsIllegal {
            HostsFileWriter.writeEntries(noBackup, listOf("127.0.0.1" to "api.example.com/path"))
        }
        assertThrowsIllegal {
            HostsFileWriter.writeEntries(noBackup, emptyList(), commentLines = listOf("bad\nline"))
        }
    }

    @Test
    fun hostsFileWriterRejectsSymlinkTarget() {
        val noBackup = temp.newFolder("no-backup-sym")
        val stateDir = File(noBackup, HostsFileWriter.STATE_DIR_NAME).apply { mkdirs() }
        val outside = temp.newFile("outside.txt").apply { writeText("secret") }
        val symlink = File(stateDir, HostsFileWriter.HOSTS_FILE_NAME).toPath()
        val created = runCatching { Files.createSymbolicLink(symlink, outside.toPath()) }.isSuccess
        if (!created) return
        try {
            HostsFileWriter.ensureDynamicHostsFile(noBackup)
            fail("Expected symlink hosts file to be rejected")
        } catch (_: IllegalStateException) {
            // Expected fail-closed rejection.
        }
    }

    @Test
    fun prootGatewayRunnerBuildsHardenedCommandAndEnvironmentAndValidatesInputs() {
        val files = temp.newFolder("files")
        val cache = temp.newFolder("cache")
        val noBackup = temp.newFolder("nobackup")
        val lib = temp.newFolder("lib")
        val root = temp.newFolder("guest-root")
        val storage = temp.newFolder("storage")
        val hosts = HostsFileWriter.ensureDynamicHostsFile(noBackup)
        val runner =
            ProotGatewayRunner(
                paths = ProotPaths(files, cache, noBackup, lib),
                openAsset = { ByteArrayInputStream(ByteArray(0)) },
            )

        val guestTmp = runner.guestTempDir(cleanStale = true, canClean = { true })
        assertEquals(File(cache.canonicalFile, "gt"), guestTmp)
        assertTrue(guestTmp.isDirectory)

        val cmd =
            runner.buildProcessCommand(
                root = root,
                storage = storage,
                hostsFile = hosts,
                guestTmp = guestTmp,
                scriptPath = ProotGatewayRunner.SCRIPT_BOOT,
            )
        assertEquals("${lib.absolutePath}/libproot.so", cmd[0])
        assertEquals(listOf("-r", root.absolutePath), cmd.subList(1, 3))
        assertTrue(cmd.contains("${storage.absolutePath}:/home/phone"))
        assertTrue(cmd.contains("${hosts.absolutePath}:/etc/hosts"))
        assertTrue(cmd.contains("${guestTmp.absolutePath}:/tmp"))
        assertEquals(ProotGatewayRunner.SCRIPT_BOOT, cmd.last())

        val env = runner.buildProcessEnvironment()
        assertEquals("${lib.absolutePath}/libloader.so", env["PROOT_LOADER"])
        assertEquals(cache.absolutePath, env["PROOT_TMP_DIR"])
        assertEquals(cache.absolutePath, env["TMPDIR"])
        assertEquals(lib.absolutePath, env["LD_LIBRARY_PATH"])
        assertEquals("${lib.absolutePath}/libtalloc.so", env["LD_PRELOAD"])
        assertEquals("/home/phone", env["HOME"])
        assertEquals("C.UTF-8", env["LANG"])
        assertFalse(env.containsKey("OPENAI_API_KEY"))

        assertThrowsIllegal {
            runner.buildProcessCommand(root, storage, hosts, guestTmp, "/tmp/evil.py")
        }
        assertThrowsIllegal {
            runner.buildProcessCommand(
                root = root,
                storage = File(storage, "bad:colon"),
                hostsFile = hosts,
                guestTmp = guestTmp,
                scriptPath = ProotGatewayRunner.SCRIPT_BOOT,
            )
        }
        assertThrowsIllegal {
            runner.buildProcessCommand(
                root = root,
                storage = File(storage, "bad\nline"),
                hostsFile = hosts,
                guestTmp = guestTmp,
                scriptPath = ProotGatewayRunner.SCRIPT_BOOT,
            )
        }

        val scopedName = "hermes-home-${"0123456789abcdef".repeat(2)}"
        val scopedRunner =
            ProotGatewayRunner(
                paths = ProotPaths(files, cache, noBackup, lib),
                openAsset = { ByteArrayInputStream(ByteArray(0)) },
                homeDirName = scopedName,
            )
        assertEquals(File(noBackup.canonicalFile, scopedName), scopedRunner.ensureStorageDir())
        assertThrowsIllegal {
            ProotGatewayRunner(
                paths = ProotPaths(files, cache, noBackup, lib),
                openAsset = { ByteArrayInputStream(ByteArray(0)) },
                homeDirName = "../escape",
            )
        }
        assertThrowsIllegal {
            ProotGatewayRunner(
                paths = ProotPaths(files, cache, noBackup, lib),
                openAsset = { ByteArrayInputStream(ByteArray(0)) },
                homeDirName = "hermes-home-nothex",
            )
        }
    }

    @Test
    fun bootConfigAndProfileSpecSerializeBootPySchemaAndValidateBounds() {
        val grant = "a".repeat(64)
        val owner = "b".repeat(64)
        val profileId = "c".repeat(32)
        val profile =
            GatewayProfileSpec(
                id = profileId,
                label = "  Loopback Relay  ",
                port = 18080,
                grant = grant,
                model = "gpt-5.2",
                apiMode = ProotGatewayRunner.API_MODE_CHAT_COMPLETIONS,
            )
        val config =
            GatewayBootConfig(
                port = 18080,
                grant = grant,
                exportOwner = owner,
                profiles = listOf(profile),
                zone = "UTC",
                login = null,
                model = "gpt-5.2",
                apiMode = ProotGatewayRunner.API_MODE_CHAT_COMPLETIONS,
                applyModel = true,
            )
        val json = JSONObject(config.toBootJsonString())
        assertEquals(18080, json.getInt("port"))
        assertEquals(grant, json.getString("grant"))
        assertEquals(owner, json.getString("export_owner"))
        assertEquals("UTC", json.getString("zone"))
        assertEquals("gpt-5.2", json.getString("model"))
        assertEquals("chat_completions", json.getString("api_mode"))
        assertTrue(json.getBoolean("apply_model"))
        val p = json.getJSONArray("profiles").getJSONObject(0)
        assertEquals(profileId, p.getString("id"))
        assertEquals("Loopback Relay", p.getString("label"))
        assertEquals(18080, p.getInt("port"))
        assertEquals(grant, p.getString("grant"))

        assertThrowsIllegal { profile.copy(port = 80) }
        assertThrowsIllegal { profile.copy(grant = "not-hex") }
        assertThrowsIllegal { profile.copy(id = "short") }
        assertThrowsIllegal { profile.copy(apiMode = "unknown") }
        assertThrowsIllegal { config.copy(port = 70000) }
        assertThrowsIllegal { config.copy(grant = "A".repeat(64)) }
        assertThrowsIllegal { config.copy(exportOwner = "xyz") }
        assertThrowsIllegal { config.copy(zone = "/UTC") }
        assertThrowsIllegal { config.copy(login = "evil-provider") }
        assertThrowsIllegal { config.copy(login = null, apiMode = null) }
    }

    private fun assertThrowsIllegal(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected validation failure.
        }
    }
}
