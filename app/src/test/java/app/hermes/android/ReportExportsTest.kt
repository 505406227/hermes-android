package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.net.InetAddress

class ReportExportsTest {
    @get:Rule val cache = TemporaryFolder()
    private val source = "/opt/data/work/demo.md"
    private val folder = "/opt/data/work/demo-export-0123456789"
    private val markdown = "# Summary\n"
    private val hash = phoneTextDigest(markdown)
    private val tool =
        SessionMessage(
            "tool",
            """{"resolved_path":"$source","files_modified":["$source"],"bytes_written":${markdown.length}}""",
            serverId = 7L,
            toolName = "write_file",
            toolCallId = "write",
        )
    private val original = requireNotNull(ServerDelivery.from(tool))
    private val item = requireNotNull(original.artifact("rose", "s1", "Test", 1L))
    private val formats =
        """{"formats":{"md":{"available":true},""" +
            """"docx":{"available":false,"reason":"documents_env_missing"},""" +
            """"pdf":{"available":false,"reason":"libreoffice_missing"}}}"""
    private val memory = mutableMapOf<String, String>()
    private var authorized = true

    private fun json(text: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(text)

    private fun result() =
        JSONObject()
            .put("ok", true)
            .put("out_dir", folder)
            .put("snapshot_sha256", hash)
            .put("requested", JSONArray().put("md"))
            .put("formats", JSONObject("""{"md":{"available":true}}"""))
            .put(
                "outputs",
                JSONObject("""{"md":{"path":"$folder/demo.md","verified":true,"images":0}}"""),
            )

    private val versions = mutableMapOf<String, String>()

    private fun service(
        server: MockWebServer,
        revokeAfterPost: Boolean = false,
        currentReceipt: (SafeLibraryArtifact) -> Boolean = { true },
        afterPost: () -> Unit = {},
    ): ReportExports {
        val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    chain.proceed(chain.request()).also {
                        if (chain.request().method == "POST") {
                            if (revokeAfterPost) authorized = false
                            afterPost()
                        }
                    }
                }.build()
        val files =
            ServerDeliveryClient(
                server.url("/"),
                transport,
                { _, _, _, verify ->
                    verify()
                    ExpandedMessageResult.Loaded(tool)
                },
                { _, _ -> { authorized } },
                DeliveryVersions(versions::get) { key, value ->
                    versions[key] = value
                    true
                },
                currentReceipt = currentReceipt,
            )
        val ledger =
            ReportLedger({ memory[it] }) { key, record ->
                if (record == null) memory.remove(key) else memory[key] = record
                true
            }
        return ReportExports(files, ledger, cache.root)
    }

    private fun MockWebServer.file(
        path: String = source,
        content: String = markdown,
    ) {
        enqueue(
            json(
                """{"root":"/opt/data","locked_root":"/opt/data","path":"/opt/data","can_change_path":false}""",
            ),
        )
        val stat = """{"path":"$path","stamp":"v1","size":${content.length}}"""
        enqueue(json(stat))
        enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/markdown")
                .setHeader(
                    "Content-Disposition",
                    "attachment; filename=\"demo.md\"",
                ).setBody(content),
        )
        enqueue(json(stat))
    }

    private fun MockWebServer.exportedMarkdown() {
        fun enqueueMetadata() {
            enqueue(json("""{"root":"/opt/data","locked_root":"/opt/data","path":"/opt/data","can_change_path":false}"""))
            enqueue(json("""{"path":"$folder/demo.md","stamp":"output","size":${markdown.length}}"""))
        }
        enqueueMetadata()
        enqueueMetadata()
        enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/markdown")
                .setHeader("Content-Disposition", "attachment; filename=\"demo.md\"")
                .setBody(markdown),
        )
        enqueueMetadata()
    }

    @Test fun serverFormatChecksFailClosedAndNeverPostOnLegacy() =
        runBlocking {
            val reasons = reportUnavailable(JSONObject(formats))
            assertNull(reasons[ReportFormat.Markdown])
            assertEquals("服务端缺少文档组件", reasons[ReportFormat.Word])
            assertEquals("服务端缺少 LibreOffice", reasons[ReportFormat.Pdf])
            assertEquals(
                3,
                reportUnavailable(JSONObject("""{"formats":{"md":{"available":"true"}}}""")).size,
            )
            assertEquals(
                "当前远程工作区不支持导出",
                reportUnavailable(
                    JSONObject(
                        """{"formats":{"md":{"available":false,"reason":"remote_workspace"}}}""",
                    ),
                )[ReportFormat.Markdown],
            )
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                server.file()
                server.enqueue(MockResponse().setResponseCode(404))
                val client = service(server)
                val preview = client.preview(item) { true }
                assertEquals(markdown, preview.content)
                for (format in ReportFormat.entries) {
                    assertEquals("当前服务不支持报告导出", preview.unavailable[format])
                    assertTrue(runCatching { client.export(preview, format, false) }.isFailure)
                }
                assertEquals(5, server.requestCount)
                repeat(5) { assertEquals("GET", server.takeRequest().method) }
                assertTrue(memory.isEmpty())
            }
        }

    @Test fun oneVerifiedWriteProducesAReopenableDownloadSeparateFromTheOriginal() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                server.file()
                server.enqueue(json(formats))
                val client = service(server)
                val preview = client.preview(item) { true }
                assertEquals(hash, preview.digest)
                repeat(4) { server.takeRequest() }
                val preflight = requireNotNull(server.takeRequest().requestUrl)
                assertEquals("/api/fs/export-report/preflight", preflight.encodedPath)
                assertEquals("s1", preflight.queryParameter("session_id"))
                assertEquals("rose", preflight.queryParameter("profile"))
                assertEquals(source, preflight.queryParameter("path"))
                server.file()
                server.enqueue(json(result().toString()))
                val delivered = client.export(preview, ReportFormat.Markdown, false)
                assertEquals("demo-export-0123456789", delivered.folder)
                assertEquals("demo.md", delivered.name)
                assertFalse(memory.toString().contains("demo"))
                assertFalse(memory.toString().contains("Summary"))
                repeat(4) { server.takeRequest() }
                val write = server.takeRequest()
                assertEquals("POST", write.method)
                assertEquals("/api/fs/export-report?profile=rose", write.path)
                val body = JSONObject(write.body.readUtf8())
                assertEquals(source, body.getString("path"))
                assertEquals("s1", body.getString("session_id"))
                assertEquals(markdown, body.getString("content"))
                assertEquals("[\"md\"]", body.getJSONArray("formats").toString())
                val reopened = service(server)
                val restored = requireNotNull(reopened.receipt(preview, ReportFormat.Markdown))
                assertEquals(delivered.marker, restored.marker)
                assertEquals(
                    delivered.marker,
                    reopened.export(preview, ReportFormat.Markdown, false).marker,
                )
                assertEquals(10, server.requestCount)
                server.exportedMarkdown()
                val destination = ByteArrayOutputStream()
                reopened.prepareSave(preview, restored) { true }.write({}, { destination })
                assertEquals(markdown, destination.toString("UTF-8"))
                repeat(4) { server.takeRequest() }
                val retrieved = requireNotNull(server.takeRequest().requestUrl)
                assertEquals("/api/fs/download", retrieved.encodedPath)
                assertEquals("$folder/demo.md", retrieved.queryParameter("path"))
                authorized = false
                assertTrue(runCatching { reopened.prepareSave(preview, restored) { true } }.isFailure)
                assertEquals(17, server.requestCount)
            }
        }

    @Test fun wrongPathsSnapshotOrFormatAndUnverifiedFilesNeverBecomeReceipts() {
        val preview = ReportPreview(item, DeliveryLease { true }, markdown, hash, emptyMap())

        fun issue() =
            requireNotNull(
                PublishedReport.verified(result(), original, preview, ReportFormat.Markdown),
            )
        val first = issue()
        val regenerated = issue()
        assertEquals(first.folder, regenerated.folder)
        assertTrue(first.marker != regenerated.marker)
        assertNull(PublishedReport.restore(item, ReportFormat.Markdown, "v2::0:bad"))
        assertEquals(
            "demo-export",
            PublishedReport.restore(item, ReportFormat.Markdown, "v1::0")?.folder,
        )

        fun checkReply(response: JSONObject) = assertNull(PublishedReport.verified(response, original, preview, ReportFormat.Markdown))
        checkReply(result().put("ok", false))
        checkReply(result().put("snapshot_sha256", "wrong"))
        checkReply(result().put("requested", JSONArray().put("pdf")))
        checkReply(result().put("out_dir", "/opt/data/work/demo-export-../outside"))
        checkReply(
            result().apply {
                getJSONObject("outputs").getJSONObject("md").put("verified", "true")
            },
        )
        checkReply(
            result().apply {
                getJSONObject("outputs").getJSONObject("md").put("path", "/opt/data/work/other.md")
            },
        )
        checkReply(result().apply { getJSONObject("outputs").put("docx", JSONObject()) })
        assertNull(PublishedReport.restore(item, ReportFormat.Word, "v1:../outside:0"))
    }

    @Test fun identicalReportsDoNotCarryEitherConfirmedOrLateExportsAcrossOwnerChanges() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()

                fun open() = LibraryArtifactIndex(prefs, "fixture")
                val index = open()
                val worker = open()
                val format = ReportFormat.Markdown

                fun replaceOwner() {
                    worker.retainProfiles(setOf("lily"))
                    worker.verifiedProfiles(setOf("rose", "lily"))
                }

                fun register(): SafeLibraryArtifact {
                    val entry = item.copy(indexOwner = requireNotNull(index.sourceOwner(item.profile)))
                    assertTrue(index.recordDeliveries(listOf(entry)))
                    return entry
                }

                suspend fun read(
                    exports: ReportExports,
                    entry: SafeLibraryArtifact,
                ): ReportPreview {
                    server.file()
                    server.enqueue(json(formats))
                    return exports.preview(entry) { true }
                }

                fun output() {
                    server.file()
                    server.enqueue(json(result().toString()))
                }

                val first = service(server, currentReceipt = index::currentReceipt)
                val before = read(first, register())
                output()
                val previous = first.export(before, format, false)
                val path = requireNotNull(item.deliveryReference()).pathKey
                val initialKey = "report." + phoneTextDigest("$path:${item.messageId}:$hash:${format.extension}")
                assertEquals(previous.marker, memory[initialKey])

                replaceOwner()
                assertFalse(before.lease.current())
                val second = service(server, currentReceipt = index::currentReceipt, afterPost = ::replaceOwner)
                val pending = read(second, register())
                assertEquals(before.digest, pending.digest)
                assertNull(second.receipt(pending, format))
                assertFalse(second.uncertain(pending, format))
                output()
                val late = runCatching { second.export(pending, format, false) }.exceptionOrNull()
                assertTrue(late is ApiException && late.maybeAccepted)
                assertFalse(pending.lease.current())
                assertEquals(1, memory.values.count { it == "pending" })
                assertEquals(previous.marker, memory[initialKey])

                val third = service(server, currentReceipt = index::currentReceipt)
                val active = read(third, register())
                assertEquals(before.digest, active.digest)
                assertNull(third.receipt(active, format))
                assertFalse(third.uncertain(active, format))
                output()
                val accepted = third.export(active, format, false)
                assertFalse(accepted.marker == previous.marker)
                assertEquals(3, memory.size)
                assertEquals(1, memory.values.count { it == "pending" })
                assertEquals(3, versions.size)
                assertEquals(30, server.requestCount)

                val reopened = open()
                val client = service(server, currentReceipt = reopened::currentReceipt)
                val fresh = read(client, reopened.all().single())
                assertEquals(accepted.marker, client.receipt(fresh, format)?.marker)
                assertFalse(client.uncertain(fresh, format))
                assertEquals(accepted.marker, client.export(fresh, format, false).marker)
                assertEquals(35, server.requestCount)
            }
        }

    @Test fun localRevocationAfterServerSuccessAndRejectedRetryKeepTheFirstUnknown() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = service(server, revokeAfterPost = true)
                server.file()
                server.enqueue(json(formats))
                val preview = client.preview(item) { true }
                server.file()
                server.enqueue(json(result().toString()))
                val format = ReportFormat.Markdown
                val error = runCatching { client.export(preview, format, false) }.exceptionOrNull()
                assertTrue(error is ApiException && error.maybeAccepted)
                assertFalse(authorized)
                assertEquals(listOf("pending"), memory.values.toList())
                authorized = true
                val restored = service(server)
                server.file()
                server.enqueue(json(formats))
                val fresh = restored.preview(item) { true }
                assertTrue(restored.uncertain(fresh, format))
                assertNull(restored.receipt(fresh, format))
                assertTrue(runCatching { restored.export(fresh, format, false) }.isFailure)
                assertEquals(15, server.requestCount)
                server.file()
                server.enqueue(MockResponse().setResponseCode(403))
                assertTrue(runCatching { restored.export(fresh, format, true) }.isFailure)
                assertTrue(restored.uncertain(fresh, format))
                assertNull(restored.receipt(fresh, format))
                assertEquals(20, server.requestCount)
            }
        }

    @Test fun missingDeliveryKeepsTheOriginalAndRequiresExplicitRegeneration() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = service(server)
                server.file()
                server.enqueue(json(formats))
                val original = client.preview(item) { true }
                server.file()
                server.enqueue(json(result().toString()))
                val format = ReportFormat.Markdown
                val saved = client.export(original, format, false)
                server.enqueue(
                    json(
                        """{"root":"/opt/data","locked_root":"/opt/data","path":"/opt/data","can_change_path":false}""",
                    ),
                )
                server.enqueue(MockResponse().setResponseCode(404))
                assertTrue(runCatching { client.prepareSave(original, saved) { true } }.isFailure)
                assertEquals(markdown, original.content)
                assertEquals(saved.marker, client.export(original, format, false).marker)
                assertEquals(12, server.requestCount)
                server.file()
                server.enqueue(json(result().toString().replace("0123456789", "1234567890")))
                val next = client.export(original, format, true)
                assertEquals("demo-export-1234567890", next.folder)
                assertTrue(runCatching { client.prepareSave(original, saved) { true } }.isFailure)
                assertEquals(17, server.requestCount)
            }
        }

    @Test fun changedSourcesAndUnknownOutcomesNeverTriggerAnAutomaticRetry() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = service(server)
                server.file()
                server.enqueue(json(formats))
                val preview = client.preview(item) { true }
                server.file(content = "# Changed\n")
                assertTrue(
                    runCatching {
                        client.export(preview, ReportFormat.Markdown, false)
                    }.isFailure,
                )
                assertEquals(9, server.requestCount)
                server.file()
                server.enqueue(json(result().put("snapshot_sha256", "wrong").toString()))
                val failure =
                    runCatching {
                        client.export(preview, ReportFormat.Markdown, false)
                    }.exceptionOrNull()
                assertTrue(failure is ApiException && failure.maybeAccepted)
                assertTrue(service(server).uncertain(preview, ReportFormat.Markdown))
                assertNull(client.receipt(preview, ReportFormat.Markdown))
                assertTrue(
                    runCatching {
                        client.export(preview, ReportFormat.Markdown, false)
                    }.isFailure,
                )
                assertEquals(14, server.requestCount)
                server.file()
                server.enqueue(json(result().toString()))
                assertEquals("demo.md", client.export(preview, ReportFormat.Markdown, true).name)
            }
        }
}
