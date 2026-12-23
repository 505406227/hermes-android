package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class AgentArchiveAdmissionTest {
    private val stage = "/scope/profiles/alpha/uploads/web-ab0123456789cdef-bot-new.tar.gz"

    private fun wire(vararg items: Pair<String, String>): ByteArray =
        TarGzCodec.writeTarGz(items.map { TarArchiveEntry(it.first, '0'.code.toByte(), it.second.encodeToByteArray()) })

    private fun reply(size: Int): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("size", size)
            .put("path", stage)
            .put("staged_upload", JSONObject().put("profile_home", "/scope/profiles/alpha").put("path", stage).put("install_id", "fixture"))

    private fun directory(vararg names: String) =
        JSONObject().put("profiles", JSONArray(names.map { JSONObject().put("name", it) })).toString()

    @Test
    fun scopeVersionContentAndPrivateDataAreBoundToTheActualFile() =
        runTest {
            val source =
                wire(
                    "pkg/distribution.yaml" to "name: new\nversion: 1.0.0\nhermes_requires: '>=1.0.8'\n",
                    "pkg/config.yaml" to "token: pretend",
                    "pkg/memories/USER.md" to "personal",
                )
            val unknown = ReviewedAgentArchive.prepare("alpha", source, null, emptySet(), "")
            assertFalse(unknown.ready)
            assertFalse(unknown.preview.versionCheck.compatible)
            val plan = ReviewedAgentArchive.prepare("alpha", source, null, emptySet(), "1.0.8")
            source.fill(0)
            assertTrue(plan.ready)
            assertTrue(plan.containsActions)
            assertTrue(plan.containsPersonal)
            assertTrue(runCatching { plan.consume("other", true, true) }.isFailure)
            assertTrue(runCatching { plan.consume("alpha", true, false) }.isFailure)
            assertTrue(runCatching { plan.consume("alpha", false, true) }.isFailure)
            val cleaned = TarGzCodec.readTarGz(plan.consume("alpha", true, true))
            assertFalse(
                cleaned
                    .single { it.path == "pkg/config.yaml" }
                    .bytes
                    .decodeToString()
                    .contains("pretend"),
            )
            assertEquals("personal", cleaned.single { it.path.endsWith("USER.md") }.bytes.decodeToString())
            assertFalse(plan.ready)
            assertTrue(runCatching { plan.consume("alpha", true, true) }.isFailure)
        }

    @Test
    fun refusesMalformedYamlUntrustedStoresAndAmbiguousHeadersBeforeUpload() =
        runTest {
            for (yaml in listOf(
                "name: demo\nname: changed",
                "name: demo\nenv_requires: *list",
                "name: demo\nenv_requires:\n  - name: TOKEN\n    default: secret",
                "name: demo\ndistribution_owned:\n  - ../other",
                "name: demo\nmisleading: true",
                "name: demo\nenv_requires:\n- name: X\n  required: maybe",
                "name: demo\n---\nname: other",
            )) {
                assertTrue(runCatching { parseDistributionYaml(yaml) }.isFailure)
                assertTrue(
                    runCatching {
                        ReviewedAgentArchive.prepare("alpha", wire("demo/distribution.yaml" to yaml), null, emptySet(), "")
                    }.isFailure,
                )
            }
            val yaml = "name: demo\nenv_requires:\n- name: REGION\n  required: false\ndistribution_owned:\n- SOUL.md"
            assertFalse(parseDistributionYaml(yaml).envRequires.single().required)
            val plan = ReviewedAgentArchive.prepare("alpha", yaml.encodeToByteArray(), null, emptySet(), "")
            assertTrue(plan.ready && plan.manifestOnly)
            assertEquals("demo/distribution.yaml", TarGzCodec.readTarGz(plan.consume("alpha", false, false)).single().path)
            for (name in listOf(
                "auth.json.bak",
                "vault/index",
                "platforms/pairing/list",
                "uploads/other",
                ".op.env",
                "a/.env",
                "shell-hooks-allowlist.json",
            )) {
                val test =
                    ReviewedAgentArchive.prepare(
                        "alpha",
                        wire("new/$name" to "private", "new/SOUL.md" to "safe"),
                        null,
                        emptySet(),
                        "",
                    )
                assertFalse(test.ready)
                assertTrue(name in test.preview.scrubbedOrBlockedEntries)
            }
            val archive = wire("new/SOUL.md" to "a", "new/soul.md" to "b")
            assertFalse(ReviewedAgentArchive.prepare("alpha", archive, null, emptySet(), "").ready)
            val plain = GZIPInputStream(archive.inputStream()).use { it.readBytes() }
            plain[0] = 'x'.code.toByte()
            val buffer = ByteArrayOutputStream()
            GZIPOutputStream(buffer).use { it.write(plain) }
            assertTrue(runCatching { TarGzCodec.readTarGz(buffer.toByteArray()) }.isFailure)
        }

    @Test
    fun stagingIsSingleUseAndCannotEscapeTheChosenProfileOrContinueAfterRevocation() =
        runTest {
            val clean = wire("new/SOUL.md" to "example")
            val plan = ReviewedAgentArchive.prepare("alpha", clean, null, emptySet(), "")
            val receipt = reply(plan.size)
            assertTrue(runCatching { acceptedAgentUpload(receipt, "beta", "bot-new.tar.gz", plan.size) }.isFailure)
            assertTrue(runCatching { acceptedAgentUpload(receipt, "alpha", "bot-new.tar.gz", plan.size + 1) }.isFailure)
            assertTrue(
                runCatching {
                    acceptedAgentUpload(reply(plan.size).put("path", "/files/x.tar.gz"), "alpha", "bot-new.tar.gz", plan.size)
                }.isFailure,
            )
            MockWebServer().use { server ->
                var allowed = true
                val client = AgentDistributionClient(server.url("/"), OkHttpClient()).guarded { allowed }
                server.enqueue(MockResponse().setBody(directory("alpha")))
                server.enqueue(MockResponse().setBody(receipt.toString()))
                val attempt = runCatching { client.importReviewed("alpha", plan, false, false, onUploaded = { allowed = false }) }
                assertTrue(attempt.exceptionOrNull() is AgentArchiveProblem)
                assertFalse(plan.ready)
                assertEquals(2, server.requestCount)
                assertEquals("/api/profiles", server.takeRequest().path)
                assertEquals("/api/chat/file-upload?profile=alpha", server.takeRequest().path)
            }
        }

    @Test
    fun checksActualVersionAndFreshDirectoryAndDoesNotSubmitAnUnreviewedServerPath() =
        runTest {
            val bytes = wire("new/SOUL.md" to "ok")
            MockWebServer().use { server ->
                val client = AgentDistributionClient(server.url("/"), OkHttpClient())
                server.enqueue(MockResponse().setBody(JSONObject().put("version", "1.0.8").toString()))
                assertEquals("1.0.8", client.hermesVersion())
                assertEquals("/api/health", server.takeRequest().path)
                server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
                val remote = client.readAgentFile("alpha", "/public/bot.tar.gz")
                val download = server.takeRequest().requestUrl!!
                assertEquals("/api/fs/download", download.encodedPath)
                assertEquals("alpha", download.queryParameter("profile"))
                val plan = ReviewedAgentArchive.prepare("alpha", remote, null, setOf("alpha"), "")
                server.enqueue(MockResponse().setBody(directory("alpha", "new")))
                assertTrue(runCatching { client.importReviewed("alpha", plan, false, false) }.exceptionOrNull() is AgentArchiveProblem)
                assertEquals("/api/profiles", server.takeRequest().path)
                assertEquals(3, server.requestCount)
                server.enqueue(MockResponse().setBody(directory("alpha")))
                server.enqueue(MockResponse().setBody(reply(plan.size).toString()))
                server.enqueue(MockResponse().setBody("""{"ok":true,"name":"new"}"""))
                server.enqueue(MockResponse().setBody(directory("alpha", "new")))
                server.enqueue(MockResponse().setBody("""{"content":"ok","exists":true}"""))
                server.enqueue(MockResponse().setBody("""{"exists":false}"""))
                val result = client.importReviewed("alpha", plan, false, false)
                assertTrue(result.verified)
                assertEquals("/api/profiles", server.takeRequest().path)
                assertEquals("/api/chat/file-upload?profile=alpha", server.takeRequest().path)
                val imported = server.takeRequest()
                assertEquals("/api/profiles/import", imported.path)
                assertEquals(stage, JSONObject(imported.body.readUtf8()).getString("archive"))
                assertEquals("/api/profiles", server.takeRequest().path)
                assertEquals("/api/profiles/new/soul", server.takeRequest().path)
                assertEquals("/api/profiles/new/desktop-overlay", server.takeRequest().path)
            }
        }
}
