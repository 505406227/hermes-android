package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.Base64

class ServerDeliveryTest {
    private val versionRecords = mutableMapOf<String, String>()
    private val path = "/opt/data/reports/周报.md"

    @Test fun windowsDevWorkspacesAreNotTheUnixDeviceTree() {
        val windows = """C:\Dev\reports\demo.md"""
        assertEquals(windows, ServerDelivery.from(receipt.copy(result = write(windows)))?.path)
        assertNull(ServerDelivery.from(receipt.copy(result = write("/dev/shm/demo.md"))))
        assertNull(ServerDelivery.from(receipt.copy(result = write("""C:\Windows\demo.md"""))))
    }

    private val image = "/home/user/.hermes/cache/generated/images/test.png"

    private fun write(
        name: String = path,
        size: Int = 6,
    ): String =
        JSONObject()
            .put("resolved_path", name)
            .put("files_modified", JSONArray().put(name))
            .put("bytes_written", size)
            .put("verified", true)
            .toString()

    private val receipt =
        Part.Tool(
            "op",
            "write_file",
            "completed",
            "",
            write(),
            1,
            false,
            serverMessageId = 21L,
        )
    private val picture =
        receipt.copy(
            name = "image_generate",
            result = """{"image":"$image","success":true}""",
        )

    private fun item(
        part: Part.Tool = receipt,
        profile: String = "rose",
        session: String = "s1",
    ) = requireNotNull(ServerDelivery.from(part)?.artifact(profile, session, "周会", 10))

    @Test fun identifiersAreScopedAndNoRawPathIsPersisted() {
        val row = item()
        assertEquals("周报.md", row.title)
        assertEquals("text/markdown", row.deliveryReference()?.mime)
        assertFalse(row.toString().contains("/opt/"))
        assertFalse(row.toString().contains("files_modified"))
        assertNotEquals(row.id, item(profile = "lily").id)
        assertNotEquals(row.id, item(session = "s2").id)
        assertNotEquals(row.id, item(receipt.copy(serverMessageId = 22)).id)
        assertNull(row.copy(messageId = 22).deliveryReference())
        assertNotEquals(row.id, item(receipt.copy(result = write("/opt/data/archive/周报.md"))).id)
        assertNull(row.copy(profile = "lily").deliveryReference())
        assertNull(row.copy(id = row.id + "a").deliveryReference())
        assertNull(row.copy(messageId = null).deliveryReference())
        assertNull(row.copy(payloadText = row.payloadText + "/path").deliveryReference())
        assertEquals(LibraryCategory.Images, item(picture).category)
        assertEquals("test.png", item(picture).title)
        assertEquals("周报.md", item(receipt.copy(result = write("D:\\exports\\周报.md"))).title)
    }

    @Test fun pathsInProseAndUntrustedToolRowsNeverBecomeDownloadTargets() {
        val bad =
            listOf(
                receipt.copy(
                    failed = true,
                ),
                receipt.copy(status = "started"),
                receipt.copy(truncated = true),
                receipt.copy(
                    device = ToolDevice.User,
                ),
                receipt.copy(awaitsDevice = true),
                receipt.copy(serverMessageId = null),
                receipt.copy(name = "terminal"),
                receipt.copy(result = """{"resolved_path":"$path"}"""),
                receipt.copy(
                    result = write().replace("\"bytes_written\":6", "\"bytes_written\":\"6\""),
                ),
                receipt.copy(result = write().replace("\"verified\":true", "\"verified\":false")),
                receipt.copy(result = write() + " trailing text"),
                receipt.copy(
                    result =
                        write().dropLast(1) + ",\"error\":\"failed\"}",
                ),
                receipt.copy(result = write().dropLast(1) + ",\"resolved_path\":\"/tmp/forged.md\"}"),
                receipt.copy(result = write(size = 0)),
                receipt.copy(result = write(size = -1)),
                receipt.copy(result = write().replace("\"bytes_written\":6", "\"bytes_written\":6.5")),
                picture.copy(result = picture.result.replace("true", "false")),
                picture.copy(result = picture.result.replace(image, "/home/user/downloads/photo.png")),
            )
        for (part in bad) assertNull(ServerDelivery.from(part))
        for (name in listOf(
            "/opt/data/../file.md",
            "/opt/data/%2e/file.md",
            "file:///opt/data/doc.md",
            "https://example.com/images/a.png",
            "/opt/data/.ssh/private.md",
            "/etc/a.txt",
            "/opt/data/.env",
            "/opt/data/a.exe",
            "/opt/data/left\u202ecsv.md",
            "//host/doc.md",
            "relative/a.txt",
            "/opt/data/a.md?token=private",
            "/opt/data/a:secret.md",
        )) {
            assertNull(name, ServerDelivery.from(receipt.copy(result = write(name))))
        }
        val prose =
            ChatMsg(
                "assistant",
                listOf(Part.Text("MEDIA:$image\n$path\n${write()}")),
                serverId = 21,
            )
        assertTrue(privateReplyRows(listOf(prose), listOf(receipt), "rose", "s1", false).isEmpty())
        assertTrue(
            privateReplyRows(
                listOf(prose.copy(parts = listOf(receipt), serverId = 55)),
                null,
                "rose",
                "s1",
                false,
            ).isEmpty(),
        )
        assertTrue(
            privateReplyRows(
                listOf(prose.copy(role = "user", parts = listOf(receipt))),
                null,
                "rose",
                "s1",
                false,
            ).isEmpty(),
        )
    }

    @Test fun repeatedReceiptsCollapseIntoOneCardUnderTheFinalAnswer() {
        val first = ChatMsg("assistant", listOf(receipt), serverId = 21)
        val second = ChatMsg("assistant", listOf(receipt.copy(serverMessageId = 22)), serverId = 22)
        val third = ChatMsg("assistant", listOf(picture.copy(serverMessageId = 23)), serverId = 23)
        val end = ChatMsg("assistant", listOf(Part.Text("好了")))
        val rows = privateReplyRows(listOf(first, second, third, end), null, "rose", "s1", false)
        assertEquals(setOf(3), rows.keys)
        assertEquals(listOf(22L, 23L), rows.getValue(3).generated.map { it.messageId })
    }

    @Test fun streamedCallsResolveOnlyTheUniqueStoredResultInTheSameTurn() =
        runBlocking {
            val committed =
                ChatMsg(
                    "assistant",
                    listOf(receipt.copy(serverMessageId = null), Part.Text("好了")),
                    serverId = 22L,
                    nativeAdmissionId = "confirmed",
                )
            val answer = committed.copy(parts = listOf(Part.Text("好了")))
            val user = ChatMsg("user", listOf(Part.Text("写周报")), serverId = 19L)
            val tool = ChatMsg("assistant", listOf(receipt), serverId = 21L)
            val key =
                requireNotNull(
                    (committed.parts.first() as Part.Tool).deliveryLookup("rose", "s1", committed),
                )
            assertNull(key.confirmedResult(listOf(user, tool, user, answer)))
            assertNull(key.confirmedResult(listOf(user, tool, tool, answer)))
            assertNull(key.confirmedResult(listOf(user, tool)))
            val resolver = ConfirmedDeliveries()
            val indexed = mutableListOf<SafeLibraryArtifact>()
            val sources = mutableListOf<Part.Tool>()
            var requests = 0
            repeat(2) {
                resolver.resolve(
                    listOf(committed),
                    "rose",
                    "s1",
                    "title",
                    {},
                    latest = {
                        requests++
                        listOf(user, tool, answer)
                    },
                    expand = { error("not truncated") },
                    add = { indexed.addAll(it) },
                    onVerifiedTools = { sources.addAll(it) },
                )
            }
            assertEquals(1, requests)
            assertEquals(21L, indexed.single().messageId)
            assertEquals(21L, sources.single().serverMessageId)
            assertEquals(receipt.result, sources.single().result)
            val displayed =
                privateReplyRows(listOf(committed), null, "rose", "s1", false, resolver::get)
            assertEquals(indexed.single(), displayed.getValue(0).generated.single())
            resolver.clear()
            assertNull(resolver.get(key))
            val short = tool.copy(parts = listOf(receipt.copy(truncated = true, result = "…")))
            resolver.resolve(
                listOf(short),
                "rose",
                "s1",
                "title",
                {},
                latest = {
                    error("not a streamed call")
                },
                expand = { message(receipt.copy(callId = "other")) },
                add = { indexed.addAll(it) },
            )
            assertEquals(1, indexed.size)
            resolver.resolve(
                listOf(short),
                "rose",
                "s1",
                "title",
                {},
                latest = {
                    error("not a streamed call")
                },
                expand = { message(receipt) },
                add = { indexed.addAll(it) },
            )
            assertEquals(2, indexed.size)
            assertEquals(
                21L,
                privateReplyRows(listOf(short), null, "rose", "s1", false, resolver::get)
                    .getValue(0)
                    .generated
                    .single()
                    .messageId,
            )
        }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun root(path: String = "/opt/data") =
        json(
            """{"path":"$path","locked_root":"$path","root":"$path","can_change_path":false,"entries":[]}""",
        )

    private fun stat(
        stamp: String = "v1",
        name: String = path,
    ) = json("""{"path":"$name","size":6,"stamp":"$stamp"}""")

    private fun content() =
        MockResponse()
            .setHeader(
                "Content-Disposition",
                "attachment; filename*=utf-8''%E5%91%A8%E6%8A%A5.md",
            ).setBody("report")

    private fun message(part: Part.Tool) =
        ExpandedMessageResult.Loaded(
            SessionMessage(
                "tool",
                part.result,
                toolName = part.name,
                toolCallId = part.callId,
                serverId = part.serverMessageId,
            ),
        )

    private fun requestRow(
        args: String = JSONObject().put("path", path).put("content", "report").toString(),
        id: Long = 20L,
    ): JSONObject {
        val function = JSONObject().put("name", receipt.name).put("arguments", args)
        val call = JSONObject().put("id", receipt.callId).put("type", "function").put("function", function)
        return JSONObject().put("id", id).put("role", "assistant").put("tool_calls", JSONArray().put(call))
    }

    private fun resultRow() =
        JSONObject()
            .put("role", "tool")
            .put("id", receipt.serverMessageId)
            .put("tool_call_id", receipt.callId)
            .put("tool_name", receipt.name)
            .put("content", receipt.result)

    private fun List<ChatMsg>.lastTool() = last().parts.single() as Part.Tool

    private fun pairedWrite(
        text: String,
        bytesWritten: Int,
    ): Part.Tool {
        val args = JSONObject().put("path", path).put("content", text)
        val earlier = readHistoryRows(JSONArray().put(requestRow(args.toString())))
        val later = readHistoryRows(JSONArray().put(resultRow().put("content", write(size = bytesWritten))))
        val page = mapHistory(later)
        assertTrue(page.lastTool().awaitsDevice)
        val paired = page.bindEarlierTools(earlier, 21L)
        assertEquals(mapHistory(earlier + later).lastTool(), paired.lastTool())
        assertEquals(paired.lastTool(), page.retainToolOrigins(paired).lastTool())
        return paired.lastTool()
    }

    @Test fun nativeLineEndingsAndBomSurvivePageBoundariesAndRejectSameSizeChangesBeforeFirstRead() =
        runBlocking {
            val lf = "甲\nb\n"
            val crlf = "甲\r\nb\r\n"
            val cases =
                listOf(
                    lf to lf,
                    lf to crlf,
                    lf to "\ufeff$lf",
                    lf to "\ufeff$crlf",
                    "\ufeff$crlf" to "\ufeff$crlf",
                    "甲\rb\r\n" to crlf,
                    "\ufeff甲\rb\n" to "\ufeff$crlf",
                )
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                for ((request, written) in cases) {
                    versionRecords.clear()
                    val size = written.encodeToByteArray().size
                    val part = pairedWrite(request, size)
                    val delivered = item(part)
                    val fingerprints = requireNotNull(delivered.writeDigest?.writeFingerprints())
                    assertEquals(listOf(phoneTextDigest(written)), fingerprints)
                    val api = client(server, message(part))
                    val stamp = """{"path":"$path","size":$size,"stamp":"same","mtimeMs":1800000000000}"""

                    fun enqueue(text: String) {
                        server.enqueue(root())
                        server.enqueue(json(stamp))
                        server.enqueue(content().setBody(text))
                        server.enqueue(json(stamp))
                    }
                    enqueue(written.replace('b', 'x'))
                    val rejected = runCatching { api.download(delivered) { true } }.exceptionOrNull()
                    assertTrue(rejected is ApiException && rejected.message.orEmpty().contains("原始写入"))
                    assertTrue(versionRecords.isEmpty())
                    enqueue(written)
                    assertEquals(written, api.download(delivered) { true }.decodeToString())
                    assertEquals(phoneTextDigest(written), versionRecords.values.single())
                }
            }
        }

    @Test fun onlyTheTwoNativePossibilitiesForTheSameLengthCanBePinnedAndOldStarsUpgradeInPlace() {
        val raw = "1\n2\n3\n"
        val windows = "1\r\n2\r\n3\r\n"
        val bom = "\ufeff$raw"
        val size = windows.encodeToByteArray().size
        val current = item(pairedWrite(raw, size))
        val digest = requireNotNull(current.writeDigest)
        assertEquals(setOf(phoneTextDigest(bom), phoneTextDigest(windows)), digest.writeFingerprints()?.toSet())
        assertNull(ServerDelivery.from(pairedWrite(raw, size + 1)))
        assertNull(ServerDelivery.from(pairedWrite("\ufeff$windows", size + 6)))
        assertNull(ServerDelivery.from(pairedWrite("\r\n", 1)))
        for (invalid in listOf("$digest:", "$digest:bad", "v2:$digest", "v2:" + phoneTextDigest(raw))) {
            assertNull(current.copy(writeDigest = invalid).deliveryReference())
        }
        val versions =
            DeliveryVersions(versionRecords::get) { key, value ->
                versionRecords[key] = value
                true
            }
        val lease = DeliveryLease { true }

        fun verify(text: String) = versions.verifyDigest(current, "source", phoneTextDigest(text), lease)
        assertTrue(runCatching { verify(raw) }.isFailure)
        assertTrue(runCatching { verify("1\r\n2\r\n3\n!") }.isFailure)
        assertTrue(versionRecords.isEmpty())
        verify(windows)
        assertTrue(runCatching { verify(bom) }.isFailure)
        verify(windows)
        for (id in listOf(current.id, requireNotNull(current.deliveryReference()).pathKey)) {
            val old = current.copy(id = id, writeDigest = phoneTextDigest(raw), kept = true)
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val index = LibraryArtifactIndex(prefs, "account")
            assertTrue(index.recordDeliveries(listOf(old)))
            assertTrue(index.recordDeliveries(listOf(current)))
            val restored = LibraryArtifactIndex(prefs, "account")
            assertEquals(old.copy(writeDigest = digest), restored.all().single())
            assertTrue(restored.currentReceipt(current))
            assertFalse(restored.currentReceipt(old))
            assertFalse(restored.recordDeliveries(listOf(old, current.copy(writeDigest = null))))
            assertFalse(restored.recordDeliveries(listOf(item(pairedWrite(raw.replace('1', '8'), size)))))
            assertEquals(digest, restored.all().single().writeDigest)
        }
    }

    @Test fun nativeNormalizationDoesNotSplitCrLfOrAstralCharactersOrRetainInvalidText() {
        for (middle in listOf("\r\n", "🦋", "\r", "\n", "\ufeff")) {
            val text = "a".repeat(8191) + middle + "\n🐱\r\n\r"
            val expected = "\ufeff" + text.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
            val proof = HistoryWriteProof.compute(7, text)
            val marker = requireNotNull(proof.forSize(expected.encodeToByteArray().size.toLong()))
            assertEquals(listOf(phoneTextDigest(expected)), marker.writeFingerprints())
            assertFalse(proof.toString().contains("🐱"))
        }
        assertNull(HistoryWriteProof.compute(7, "\ud800").forSize(1))
    }

    @Test fun expandedWriteReceiptSelectsCandidatesOnlyAfterItsFullSizeIsKnown() =
        runBlocking {
            val complete = pairedWrite("a\nb\n", 9)
            val brief = complete.copy(truncated = true, result = "…")
            val resolver = ConfirmedDeliveries()
            val files = mutableListOf<SafeLibraryArtifact>()
            resolver.resolve(
                listOf(ChatMsg("assistant", listOf(brief), serverId = 21L)),
                "rose",
                "s1",
                "周会",
                {},
                latest = { error("not a streamed call") },
                expand = { message(complete) },
                add = { files.addAll(it) },
            )
            assertEquals(listOf(phoneTextDigest("\ufeffa\r\nb\r\n")), files.single().writeDigest?.writeFingerprints())
        }

    @Test fun originalWriteSurvivesPaginationAndColdReloadWithoutItsArguments() {
        val older = readHistoryRows(JSONArray().put(requestRow()))
        val results = readHistoryRows(JSONArray().put(resultRow()))
        val digest = phoneTextDigest("report")
        val committed = mapHistory(older + results)
        val current = mapHistory(results)
        assertTrue(current.lastTool().awaitsDevice)
        assertEquals(digest, committed.lastTool().writeProof?.original)
        assertEquals(
            digest,
            current
                .bindEarlierTools(older, 21L)
                .lastTool()
                .writeProof
                ?.original,
        )
        assertEquals(
            digest,
            current
                .retainToolOrigins(committed)
                .lastTool()
                .writeProof
                ?.original,
        )
        val different = mapHistory(listOf(results.single().copy(content = write(size = 8))))
        assertNull(
            different
                .retainToolOrigins(committed)
                .lastTool()
                .writeProof
                ?.original,
        )
        val expected = item(committed.lastTool())
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val index = LibraryArtifactIndex(prefs, "account")
        assertTrue(index.recordDeliveries(listOf(expected)))
        assertTrue(index.setKept(expected, true))
        val reopened = LibraryArtifactIndex(prefs, "account")
        assertEquals(digest, reopened.all().single().writeDigest)
        assertTrue(reopened.all().single().kept)
        assertFalse(reopened.recordDeliveries(listOf(item())))
        assertFalse(reopened.currentReceipt(item()))
        assertTrue(reopened.currentReceipt(expected))
        assertFalse(prefs.all.toString().contains("report"))
        assertFalse(prefs.all.toString().contains(path))
        assertNull(expected.copy(writeDigest = "bogus").deliveryReference())
        assertNull(item(picture).copy(writeDigest = digest).deliveryReference())

        val legacy = item().copy(id = requireNotNull(item().deliveryReference()).pathKey, kept = true)
        val old = LibraryArtifactIndex(prefs, "legacy")
        assertTrue(old.recordDeliveries(listOf(legacy)))
        assertTrue(old.recordDeliveries(listOf(expected)))
        assertEquals(legacy.copy(writeDigest = digest), old.all().single())
        assertFalse(old.currentReceipt(item()))
        assertTrue(old.currentReceipt(expected))
        assertFalse(old.currentReceipt(legacy))
    }

    @Test fun originalContentBindsOnlyToOneUnambiguousVisibleWriteInTheSameTurn() {
        val duplicate = requestRow().apply { getJSONArray("tool_calls").put(getJSONArray("tool_calls").get(0)) }
        for (request in listOf(
            duplicate,
            requestRow(id = 21L),
            requestRow().put("display_kind", "hidden"),
            requestRow().put("display_content", "preview"),
            requestRow().put("truncated", true),
            requestRow("""{"path":"x","content":"a","content":"b"}"""),
            requestRow("""{"path":"x","content":"a","device":"user"}"""),
            requestRow("""{"path":"x","content":"a","cross_profile":true}"""),
        )) {
            val rows = readHistoryRows(JSONArray().put(request).put(resultRow()))
            assertNull(mapHistory(rows).lastTool().writeProof?.original)
        }
        val pair = JSONArray().put(requestRow()).put(resultRow())
        assertNull(mapHistory(readHistoryRows(pair, fromPreview = true)).lastTool().writeProof?.original)
        val (call, result) = readHistoryRows(pair)
        val user = SessionMessage("user", "next")
        assertNull(mapHistory(listOf(call, user, result)).lastTool().writeProof?.original)
        assertNull(mapHistory(listOf(call, result, result.copy(serverId = 22L))).lastTool().writeProof?.original)
        assertNull(mapHistory(listOf(call, result.copy(toolCallId = "other"))).lastTool().writeProof?.original)
        assertNull(mapHistory(listOf(call, result.copy(toolDevice = ToolDevice.User))).lastTool().writeProof?.original)
        assertEquals(
            phoneTextDigest("report"),
            mapHistory(listOf(call, user.copy(displayKind = "steer"), result)).lastTool().writeProof?.original,
        )
    }

    private fun client(
        server: MockWebServer,
        response: ExpandedMessageResult = message(receipt),
        permitted: () -> Boolean = { true },
        currentReceipt: (SafeLibraryArtifact) -> Boolean = { true },
    ) = ServerDeliveryClient(
        server.url("/"),
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                verifyNativeWriteGuard(chain.request())
                chain.proceed(chain.request())
            }.build(),
        expand = { profile, session, row, guard ->
            guard()
            assertEquals("rose", profile)
            assertEquals("s1", session)
            assertEquals(21L, row)
            response
        },
        permission = { _, _ -> permitted },
        currentReceipt = currentReceipt,
        versions =
            DeliveryVersions(versionRecords::get) { key, value ->
                versionRecords[key] = value
                true
            },
    )

    @Test fun aHiddenNewerFileStillBlocksOldFavoriteDownloadsOnRestart() =
        runBlocking {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val index = LibraryArtifactIndex(prefs, "account")
            val older = item()
            val replacement = item(receipt.copy(serverMessageId = 22))
            assertTrue(index.recordDeliveries(listOf(older)))
            assertTrue(index.setKept(older, true))
            assertTrue(index.recordDeliveries(listOf(replacement)))
            assertTrue(index.dismiss(replacement))
            val reopened = LibraryArtifactIndex(prefs, "account")
            assertFalse(reopened.recordDeliveries(listOf(older, replacement)))
            assertTrue(reopened.all().single().kept)
            assertFalse(reopened.currentReceipt(older))
            assertTrue(reopened.currentReceipt(item(profile = "lily")))
            assertTrue(reopened.currentReceipt(item(session = "s2")))
            assertTrue(
                reopened.currentReceipt(item(receipt.copy(result = write("/opt/data/archive/周报.md")))),
            )
            assertTrue(LibraryArtifactIndex(prefs, "other").currentReceipt(older))
            assertFalse(prefs.all.toString().contains("/opt/data"))
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = client(server, currentReceipt = reopened::currentReceipt)
                val error = runCatching { client.download(older) { true } }.exceptionOrNull()
                assertTrue(error is ApiException && error.message.orEmpty().contains("较新的文件"))
                assertEquals(0, server.requestCount)
                assertTrue(versionRecords.isEmpty())
            }
            assertTrue(reopened.restoreDismissed(replacement))
            reopened.clear()
            val afterClear = LibraryArtifactIndex(prefs, "account")
            assertFalse(afterClear.currentReceipt(older))
            val latest = item(receipt.copy(serverMessageId = 23))
            assertTrue(afterClear.recordDeliveries(listOf(latest)))
            assertTrue(afterClear.currentReceipt(latest))
            assertFalse(index.currentReceipt(replacement))
        }

    @Test fun downloadsRecheckTheMessageDirectoryAndSnapshot() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                server.enqueue(root())
                server.enqueue(stat())
                server.enqueue(content())
                server.enqueue(stat())
                assertEquals("report", client(server).download(item()) { true }.decodeToString())
                assertEquals("/api/files?profile=rose", server.takeRequest().path)
                for (method in listOf("stat", "download", "stat")) {
                    val request = requireNotNull(server.takeRequest().requestUrl)
                    assertEquals("/api/fs/$method", request.encodedPath)
                    assertEquals(path, request.queryParameter("path"))
                    assertEquals("rose", request.queryParameter("profile"))
                    assertEquals("s1", request.queryParameter("session_id"))
                }
            }
        }

    @Test fun inaccessibleOrChangedSourcesCannotLoadBytes() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                for (response in listOf(
                    ExpandedMessageResult.Hidden,
                    ExpandedMessageResult.NotFound,
                    ExpandedMessageResult.Denied("no"),
                    message(receipt.copy(result = write("/opt/data/another/周报.md"))),
                    message(receipt.copy(serverMessageId = 22L)),
                    message(picture),
                )) {
                    assertTrue(
                        runCatching {
                            client(server, response).download(item()) { true }
                        }.isFailure,
                    )
                }
                assertTrue(
                    runCatching {
                        client(server, permitted = { false }).download(item()) { true }
                    }.isFailure,
                )
                assertEquals(0, server.requestCount)
                server.enqueue(root("/opt/dat"))
                server.enqueue(root())
                server.enqueue(stat(name = "/etc/file.md"))
                repeat(2) {
                    assertTrue(runCatching { client(server).download(item()) { true } }.isFailure)
                }
                assertEquals(3, server.requestCount)
                repeat(3) {
                    assertFalse(
                        server
                            .takeRequest()
                            .path
                            .orEmpty()
                            .contains("download"),
                    )
                }
                server.enqueue(root())
                server.enqueue(stat())
                server.enqueue(content())
                server.enqueue(stat("v2"))
                assertTrue(runCatching { client(server).download(item()) { true } }.isFailure)
                server.enqueue(root())
                server.enqueue(stat())
                server.enqueue(
                    content().setHeader("Content-Disposition", "attachment; filename=wrong.md"),
                )
                assertTrue(runCatching { client(server).download(item()) { true } }.isFailure)
            }
        }

    @Test fun aRecreatedBotPinsItsOwnBytesAndRejectsAnEarlierOwnersLateDelivery() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()

                fun open() = LibraryArtifactIndex(prefs, "fixture")
                val index = open()
                val first = item()
                val original = client(server, currentReceipt = index::currentReceipt)
                assertTrue(index.recordDeliveries(listOf(first)))
                assertEquals("", first.indexOwner)

                fun queue(text: String) {
                    server.enqueue(root())
                    server.enqueue(stat())
                    server.enqueue(content().setBody(text))
                    server.enqueue(stat())
                }
                queue("report")
                assertEquals("report", original.download(first) { true }.decodeToString())
                val prior = phoneTextDigest("report")
                val oldKey =
                    phoneTextDigest(
                        "${first.profile}\u0000${first.sessionId}\u0000${first.id}\u0000${first.messageId}\u0000source",
                    )
                assertEquals(prior, versionRecords[oldKey])
                assertEquals(prior, original.editorDigest(first) { true })
                val oldLease = original.lease(first) { true }
                val versions =
                    DeliveryVersions(versionRecords::get) { key, value ->
                        versionRecords[key] = value
                        true
                    }
                versions.verifyDigest(first, "output", prior, oldLease)

                val worker = open()
                worker.retainProfiles(setOf("lily"))
                worker.verifiedProfiles(setOf("rose", "lily"))
                val next = first.copy(indexOwner = requireNotNull(worker.sourceOwner("rose")))
                assertNotEquals(first.indexOwner, next.indexOwner)
                assertTrue(worker.recordDeliveries(listOf(next)))
                assertFalse(index.currentReceipt(first))
                assertTrue(index.currentReceipt(next))
                assertFalse(oldLease.current())
                assertTrue(runCatching { original.editorDigest(first) { true } }.isFailure)
                assertTrue(runCatching { original.editorDigest(next) { true } }.isFailure)
                assertEquals(4, server.requestCount)

                queue("second")
                assertEquals("second", original.download(next) { true }.decodeToString())
                val replacement = phoneTextDigest("second")
                val currentLease = original.lease(next) { true }
                versions.verifyDigest(next, "output", replacement, currentLease)
                val pinned = versionRecords.toMap()
                assertEquals(4, pinned.size)
                assertEquals(prior, pinned[oldKey])
                assertTrue(runCatching { versions.verifyDigest(first, "late", prior, oldLease) }.isFailure)
                assertTrue(runCatching { versions.verifyDigest(next, "output", prior, currentLease) }.isFailure)
                assertTrue(runCatching { original.download(first) { true } }.isFailure)
                assertEquals(8, server.requestCount)
                assertEquals(pinned, versionRecords)

                val reopened = open()
                val client = client(server, currentReceipt = reopened::currentReceipt)
                val restored = reopened.all().single()
                assertEquals(next.indexOwner, restored.indexOwner)
                assertEquals(replacement, client.editorDigest(restored) { true })
                queue("second")
                assertEquals("second", client.download(restored) { true }.decodeToString())
                queue("report")
                val changed = runCatching { client.download(restored) { true } }.exceptionOrNull()
                assertTrue(changed is ApiException && changed.message.orEmpty().contains("上次取回"))
                assertEquals(16, server.requestCount)
                assertEquals(pinned, versionRecords)
            }
        }

    @Test fun sameSizeReplacementDoesNotBecomeAnEarlierVerifiedDownload() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)

                fun files(body: String) {
                    server.enqueue(root())
                    server.enqueue(stat())
                    server.enqueue(content().setBody(body))
                    server.enqueue(stat())
                }
                files("report")
                assertEquals("report", client(server).download(item()) { true }.decodeToString())
                files("second")
                val changed = runCatching { client(server).download(item()) { true } }.exceptionOrNull()
                assertTrue(changed is ApiException && changed.message!!.contains("上次取回"))
                assertFalse(versionRecords.toString().contains("report"))
                assertFalse(versionRecords.toString().contains(path))
            }
        }

    @Test fun firstDownloadCannotPinAnEqualLengthReplacementWithTheSameNameAndStamp() =
        runBlocking {
            val rows = readHistoryRows(JSONArray().put(requestRow()).put(resultRow()))
            val original = item(mapHistory(rows).lastTool())
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                for (body in listOf("second", "report")) {
                    server.enqueue(root())
                    server.enqueue(stat())
                    server.enqueue(content().setBody(body))
                    server.enqueue(stat())
                }
                val changed = runCatching { client(server).download(original) { true } }.exceptionOrNull()
                assertTrue(changed is ApiException && changed.message.orEmpty().contains("原始写入"))
                assertTrue(versionRecords.isEmpty())
                assertEquals("report", client(server).download(original) { true }.decodeToString())
                assertEquals(phoneTextDigest("report"), versionRecords.values.single())
            }
        }

    @Test fun localModificationAfterTheToolReceiptRejectsABarePathWithoutReadingTheFile() =
        runBlocking {
            val row = readHistoryRows(JSONArray().put(resultRow().put("timestamp", 1800000000))).single()
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = client(server, ExpandedMessageResult.Loaded(row))
                server.enqueue(root())
                server.enqueue(json("""{"path":"$path","size":6,"stamp":"v1","mtimeMs":1800000001001}"""))
                server.enqueue(MockResponse().setResponseCode(409))
                assertTrue(runCatching { client.download(item()) { true } }.isFailure)
                assertEquals(2, server.requestCount)
                assertTrue(versionRecords.isEmpty())
            }
        }

    @Test fun mediaRequiresTheExactReceiptAndDecodesOnlyAnImageOfTheDeclaredType() =
        runBlocking {
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val client = client(server, message(picture))
                val bytes = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
                val data = Base64.getEncoder().encodeToString(bytes)
                server.enqueue(json("""{"data_url":"data:image/png;base64,$data"}"""))
                assertTrue(bytes.contentEquals(client.download(item(picture)) { true }))
                val request = requireNotNull(server.takeRequest().requestUrl)
                assertEquals("/api/media", request.encodedPath)
                assertEquals("rose", request.queryParameter("profile"))
                assertEquals(image, request.queryParameter("path"))
                for (response in listOf(
                    json("""{"data_url":"data:image/gif;base64,$data"}"""),
                    json("""{"data_url":"data:image/png;base64,YWJj"}"""),
                    MockResponse()
                        .setResponseCode(
                            302,
                        ).setHeader("Location", server.url("/redirected")),
                    MockResponse().setResponseCode(403),
                )) {
                    server.enqueue(response)
                    assertTrue(runCatching { client.download(item(picture)) { true } }.isFailure)
                }
                assertEquals(5, server.requestCount)
            }
        }
}
