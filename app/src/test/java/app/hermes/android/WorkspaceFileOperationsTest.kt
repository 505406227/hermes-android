package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceFileOperationsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun botSaveReadsBackAndReportUsesOnlyTheVerifiedNewText() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val next = "# 结果\n\n第二段 🪐\r\n"
                f.enqueue("""{"cwd":"/work"}""", sampleDirectory("/work"))
                val listing = f.files.directory(FileArea.Workspace, null) {}
                val entry = listing.entries.single()
                f.botDocument()
                val proof = f.files.reference(entry, null) {}
                val original = f.files.preview(proof, {})
                val edited = original.edit(next)
                assertTrue(edited.dirty)
                assertFalse(edited.canExport)
                assertTrue(runCatching { f.files.preflight(edited) {} }.isFailure)
                f.save("old", next)
                val saved = f.files.save(edited) {}
                assertEquals(next, saved.source?.text)
                assertEquals(next, saved.draft)
                assertEquals("2", saved.file.stat?.stamp)
                assertFalse(saved.dirty)
                assertTrue(saved.canExport)
                f.preflight(next)
                val ready = saved.copy(preflight = f.files.preflight(saved) {})
                assertFalse(ready.offered(ReportFormat.Pdf))
                assertFalse(ready.offered(ReportFormat.Word))
                assertTrue(ready.offered(ReportFormat.Markdown))
                assertFalse(ready.edit("changed").offered(ReportFormat.Markdown))
                f.export(next, sampleReceipt(next))
                val result = f.files.export(ready, ReportFormat.Markdown, false) {}
                assertEquals("/work/report-export/report.md", result.outputPath)
                assertEquals(phoneTextDigest(next), result.snapshotDigest)
                val requests = f.requests()
                assertTrue(requests.all { it.requestUrl?.queryParameter("profile") == f.owner.profile })
                val posts = requests.filter { it.method == "POST" }
                assertEquals(listOf("/api/fs/write-text", "/api/fs/export-report"), posts.map { it.requestUrl?.encodedPath })
                for (request in posts) {
                    val payload = JSONObject(request.body.readUtf8())
                    assertEquals(SAMPLE_FILE, payload.getString("path"))
                    assertEquals(next, payload.getString("content"))
                    assertFalse(payload.has("session_id"))
                }
            }
        }

    @Test
    fun aStreamedEightMiBReportEditsTheFullPinnedSourceWithoutUsingAttachmentTransfer() =
        runBlocking {
            WorkspaceFixture().use { f ->
                // Only one large source. A short replacement lets us inspect the actual write without
                // holding an additional multi-megabyte upload in MockWebServer's request history.
                val text = "# " + "x".repeat(MAX_WORKSPACE_TEXT_EDIT_BYTES - 4) + "é"
                val size = text.encodeToByteArray().size
                assertEquals(MAX_REPORT_SOURCE_BYTES, size.toLong())
                val receipt = """{"resolved_path":"$SAMPLE_FILE","files_modified":["$SAMPLE_FILE"],"bytes_written":$size}"""
                val tool = Part.Tool("call", "write_file", "completed", "", receipt, 1L, false, serverMessageId = 9L)
                val item =
                    requireNotNull(ServerDelivery.from(tool)?.artifact("rose", "s1", "报告", 1L))
                        .copy(writeDigest = phoneTextDigest(text))
                val reference = requireNotNull(item.deliveryReference())
                assertTrue(reference.large && reference.canPreviewReport && reference.canEditPreview)
                assertTrue(item.transferContent() == null)
                val edition = f.tracker.recordVerifiedTools(f.source, "报告", listOf(tool)).single()
                f.message =
                    ExpandedMessageResult.Loaded(
                        SessionMessage("tool", receipt, serverId = 9L, toolName = "write_file", toolCallId = "call"),
                    )
                val editor = f.fromLibrary(item) { f.access }
                assertTrue(runCatching { editor.locate(edition) {} }.isFailure)
                assertTrue(runCatching { f.delivery.download(item) { true } }.isFailure)
                assertEquals(0, f.server.requestCount)

                f.queueDelivery(text)
                f.enqueue(SAMPLE_FORMATS)
                val preview = f.reportClient(temporary.root).preview(item) { f.access }
                assertTrue(preview.truncated)
                assertTrue(preview.content.length < text.length)
                assertEquals(item.writeDigest, preview.digest)
                assertEquals(preview.digest, f.delivery.editorDigest(item) { f.access })
                f.botDocument(text)
                val document = editor.preview(editor.locate(edition) {}, {})
                assertTrue(document.editable && document.canExport)
                assertEquals(text.length, document.draft.length)
                assertEquals(preview.digest, phoneTextDigest(document.draft))
                assertTrue(document.draft.endsWith("é"))
                assertTrue(document.section.end < document.draft.length)
                val before = f.server.requestCount
                assertTrue(runCatching { editor.save(document.edit(text + "!")) {} }.isFailure)
                assertEquals(before, f.server.requestCount)

                val replacement = "# 修改后\n"
                f.save(text, replacement)
                val saved = editor.save(document.edit(replacement)) {}
                assertTrue(saved.editable && !saved.dirty)
                assertEquals(replacement, saved.source?.text)
                assertEquals(preview.digest, f.delivery.editorDigest(item) { f.access })
                val requests = f.requests()
                assertEquals(1, requests.count { it.requestUrl?.encodedPath == "/api/fs/download" })
                assertEquals(3, requests.count { it.requestUrl?.encodedPath == "/api/fs/read-text" })
                assertTrue(requests.all { it.requestUrl?.queryParameter("profile") == "rose" })
                val post = requests.single { it.method == "POST" }
                assertEquals("/api/fs/write-text", post.requestUrl?.encodedPath)
                val body = JSONObject(post.body.readUtf8())
                assertEquals("s1", body.getString("session_id"))
                assertEquals(SAMPLE_FILE, body.getString("path"))
                assertEquals(replacement, body.getString("content"))
                f.access = false
                assertTrue(runCatching { editor.locate(edition) {} }.isFailure)
                assertEquals(requests.size, f.server.requestCount)
            }
        }

    @Test
    fun truncatedMalformedBinaryAndChangedSnapshotsCannotBeWrittenOrExported() =
        runBlocking {
            WorkspaceFixture().use { f ->
                f.enqueue(sampleDirectory("/work"))
                val entry =
                    f.client
                        .listFs("rose", "/work")
                        .entries
                        .single()
                f.botDocument(partial = true)
                val partial = f.files.preview(f.files.reference(entry, null) {}, {})
                for (source in listOf(
                    requireNotNull(partial.source),
                    WorkspaceFileTextContent(SAMPLE_FILE, "abc", true, false, 3),
                    WorkspaceFileTextContent(SAMPLE_FILE, "\uFFFD", false, false, 3),
                    WorkspaceFileTextContent(SAMPLE_FILE, "abc", false, false, 3, encoding = "utf-16"),
                )) {
                    val item = partial.copy(source = source)
                    assertFalse(item.editable)
                    assertFalse(item.canExport)
                    assertEquals(item, item.edit("overwrite"))
                    assertTrue(runCatching { f.files.save(item) {} }.isFailure)
                    assertTrue(runCatching { f.client.exportReport("rose", source, ReportFormat.Markdown) }.isFailure)
                }
                f.enqueue(sampleText("abc").replace("\"byteSize\":3", "\"byteSize\":4"))
                assertTrue(f.client.readText("rose", SAMPLE_FILE).truncated)
                f.botDocument()
                val draft = f.files.preview(f.files.reference(entry, null) {}, {}).edit("mine")
                f.enqueue(sampleStat("old", "different"))
                assertTrue(runCatching { f.files.save(draft) {} }.isFailure)
                f.enqueue(sampleStat("old"), sampleText("new"), sampleStat("new"))
                assertTrue(runCatching { f.files.save(draft) {} }.isFailure)
                assertTrue(f.requests().all { it.method == "GET" })
            }
        }

    @Test
    fun instanceSaveUsesOnlyManagedEndpointsAndComparesFullSnapshot() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val before = sampleManaged("/work", sampleEntry(SAMPLE_FILE, 3))
                val after = sampleManaged("/work", sampleEntry(SAMPLE_FILE, 3, 101.0))

                fun content(text: String) =
                    MockResponse()
                        .setHeader("Content-Disposition", "attachment; filename=\"report.md\"")
                        .setHeader("Content-Type", "text/markdown")
                        .setBody(text)
                f.enqueue(before, before)
                f.add(content("old"))
                f.enqueue(before, before)
                f.add(content("old"))
                f.enqueue(
                    before,
                    JSONObject()
                        .put("ok", true)
                        .put("path", SAMPLE_FILE)
                        .put("entry", sampleEntry(SAMPLE_FILE, 3, 101.0))
                        .toString(),
                    after,
                )
                f.add(content("new"))
                f.enqueue(after)
                val directory = f.files.directory(FileArea.Managed, null) {}
                val reference = f.files.reference(directory.entries.single(), directory.lockedRoot) {}
                val original = f.files.preview(reference, {})
                assertEquals("old", original.draft)
                val saved = f.files.save(original.edit("new")) {}
                assertFalse(saved.dirty)
                assertEquals("new", saved.source?.text)
                assertFalse(saved.canExport)
                val requests = f.requests()
                assertTrue(requests.all { it.requestUrl!!.encodedPath.startsWith("/api/files") })
                val upload = requests.single { it.method == "POST" }
                assertEquals("/api/files/upload-stream", upload.requestUrl?.encodedPath)
                val body = upload.body.readUtf8()
                assertTrue(body.contains("name=\"overwrite\"") && body.contains("true"))
                assertTrue(body.contains("new") && body.contains(SAMPLE_FILE))
            }
        }

    @Test
    fun malformedConflictingOrMissingReceiptsAreUnconfirmedAndNeverReplayed() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val bodies =
                    listOf(
                        """{"ok":true,"path":"/work/other.md","byteSize":3}""",
                        """{"ok":true,"ok":false,"path":"/work/report.md","byteSize":3}""",
                        """{"ok":true,"path":"/work/report.md","byteSize":4}""",
                        """{"ok":true,"success":false,"path":"/work/report.md","byteSize":3}""",
                        """{"ok":true,"path":"/work/report.md","byteSize":3,"ref":{"profile":"lily"}}""",
                        """{"ok":true,"path":"/work/report.md","byteSize":3,"ref":{"session_id":"other"}}""",
                        """{"ok":true,"path":"/work/report.md","byteSize":3,"ref":{"path":"/work/stale.md"}}""",
                        """{"path":"/work/report.md","byteSize":3}""",
                        "not json",
                    )
                for (body in bodies) {
                    f.enqueue(body)
                    val issue = runCatching { f.client.writeText("rose", SAMPLE_FILE, "new", "s1") }.exceptionOrNull()
                    assertTrue(body, issue is ApiException && issue.maybeAccepted && !issue.retryable)
                }
                assertEquals(bodies.size, f.server.requestCount)
                f.enqueue("""{"ok":true,"path":"/work/other"}""")
                val deletion = f.client.deleteBatch("rose", listOf(SAMPLE_FILE))
                assertEquals(setOf(SAMPLE_FILE), deletion.unconfirmedPaths)
                assertTrue(deletion.deletedPaths.isEmpty())
            }
        }

    @Test
    fun multipartRetryAfterZeroCannotReopenOrResendTheSource() =
        runBlocking {
            WorkspaceFixture().use { f ->
                var opens = 0
                f.add(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
                f.enqueue("""{"ok":true}""")
                val failure =
                    runCatching {
                        f.client.uploadStream("rose", "/work", "file.txt", 4L, "text/plain", false) {
                            opens++
                            "test".byteInputStream()
                        }
                    }.exceptionOrNull()
                assertTrue(failure is ApiException && failure.maybeAccepted)
                assertEquals(1, opens)
                assertEquals(1, f.server.requestCount)
                assertTrue(
                    f
                        .requests()
                        .single()
                        .body
                        .readUtf8()
                        .contains("false"),
                )
            }
        }

    @Test
    fun sixSameBasenamesWithDifferentParentsKeepEveryFailedAndUnconfirmedPath() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val paths = (1..6).map { "/work/$it/report.md" }
                val selected =
                    paths.map { path ->
                        val parent = requireNotNull(workspaceParentPath(path))
                        f.enqueue(sampleManaged(parent, sampleEntry(path, 1)))
                        f.client
                            .listFiles("rose", parent)
                            .entries
                            .single()
                    }
                for ((index, path) in paths.take(5).withIndex()) {
                    f.enqueue(sampleManaged(requireNotNull(workspaceParentPath(path)), sampleEntry(path, 1)))
                    when (index) {
                        1 -> f.add(MockResponse().setResponseCode(409))
                        4 -> f.enqueue("""{"ok":true}""")
                        else -> f.enqueue(JSONObject().put("path", path).put("ok", true).toString())
                    }
                }
                val result = f.files.delete(selected, "/work") {}
                assertEquals(listOf(paths[0], paths[2], paths[3]), result.deletedPaths)
                assertEquals(setOf(paths[1], paths[4], paths[5]), result.failedPaths.keys)
                assertEquals(setOf(paths[4]), result.unconfirmedPaths)
                val calls = f.requests().filter { it.method == "DELETE" }
                assertEquals(paths.take(5), calls.map { JSONObject(it.body.readUtf8()).getString("path") })
            }
        }

    @Test
    fun aDownloadWithTheRightPathStampAndLengthStillHasToMatchTheDisplayedText() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val cache = temporary.newFolder()
                f.enqueue(sampleDirectory("/work"))
                val entry =
                    f.client
                        .listFs("rose", "/work")
                        .entries
                        .single()
                f.botDocument()
                val original = f.files.preview(f.files.reference(entry, null) {}, {})
                for (payload in listOf("bad", "old")) {
                    f.enqueue(sampleStat("old"), sampleStat("old"))
                    f.add(MockResponse().setHeader("Content-Disposition", "attachment; filename=report.md").setBody(payload))
                    f.enqueue(sampleStat("old"))
                    val destination = java.io.ByteArrayOutputStream()
                    var opened = false
                    val transfer = f.files.prepareCopy(original, cache, "fixture", { true }) { _, _ -> }
                    val copied =
                        runCatching {
                            transfer.write({ "fixture" }) {
                                opened = true
                                destination
                            }
                        }
                    assertEquals(payload == "old", copied.isSuccess)
                    assertEquals(payload == "old", opened)
                    assertEquals(if (opened) "old" else "", destination.toByteArray().decodeToString())
                    assertTrue(cache.listFiles().orEmpty().isEmpty())
                }
                assertTrue(f.requests().all { it.method == "GET" })
            }
        }

    @Test
    fun sameUriSameLengthDifferentBytesAndRevocationAreRejectedBeforeUpload() =
        runBlocking {
            val cache = temporary.newFolder()
            var bytes = "abc"
            var allowed = true
            val source =
                WorkspaceUploadSource(
                    cache,
                    { WorkspaceUploadMetadata("name.md", 3L, "text/markdown") },
                    { bytes.byteInputStream() },
                )
            val result =
                runCatching {
                    source.withSelection({ check(allowed) }) { _, _, _, open ->
                        bytes = "xyz"
                        open().use { it.readBytes() }
                    }
                }
            assertTrue(result.isFailure)
            assertTrue(cache.listFiles().orEmpty().isEmpty())
            val current =
                source.withSelection({ check(allowed) }) { name, size, _, open ->
                    assertEquals(3L, size)
                    assertEquals("name.md", name)
                    open().use { it.readBytes().decodeToString() }
                }
            assertEquals("xyz", current)
            assertTrue(
                runCatching {
                    source.withSelection({ check(allowed) }) { _, _, _, open ->
                        allowed = false
                        open().close()
                    }
                }.isFailure,
            )
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        }

    @Test
    fun sessionScopedReceiptMustStillResolveToTheOriginalMessage() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val markdown = "MEDIA:$SAMPLE_FILE"
                val tracked = f.tracker.recordMessage(f.source, "合成", markdown, messageId = 8L).single()
                val row = SessionMessage("assistant", markdown, serverId = 8L)
                for (other in listOf(
                    row.copy(content = "MEDIA:/work/not-the-same.md"),
                    row.copy(role = "user"),
                    row.copy(truncated = true),
                    row.copy(serverId = 10),
                )) {
                    f.message = ExpandedMessageResult.Loaded(other)
                    assertTrue(runCatching { f.files.locate(tracked) {} }.isFailure)
                }
                f.message = ExpandedMessageResult.Loaded(row)
                val other = tracked.copy(scope = f.source.copy(profile = "another"))
                assertTrue(runCatching { f.files.locate(other) {} }.isFailure)
                assertEquals(0, f.server.requestCount)
                f.enqueue(sampleStat("ok"))
                val selected = f.files.locate(tracked) {}
                assertEquals("s1", selected.sessionId)
                assertEquals(
                    "s1",
                    f
                        .requests()
                        .single()
                        .requestUrl!!
                        .queryParameter("session_id"),
                )
                f.message = ExpandedMessageResult.Hidden
                assertTrue(runCatching { f.files.verifyFile(selected) {} }.isFailure)
                assertEquals(1, f.server.requestCount)
            }
        }

    @Test
    fun wrongReportDestinationAndLostAcknowledgementStayPendingAcrossRechecks() =
        runBlocking {
            WorkspaceFixture().use { f ->
                f.enqueue(sampleDirectory("/work"))
                val entry =
                    f.client
                        .listFs("rose", "/work")
                        .entries
                        .single()
                f.botDocument()
                val doc = f.files.preview(f.files.reference(entry, null) {}, {})
                f.preflight("old", "1")
                val ready = doc.copy(preflight = f.files.preflight(doc) {})
                f.export("old", sampleReceipt("old", "/work/other/report.md"), stamp = "1")
                val failure = runCatching { f.files.export(ready, ReportFormat.Markdown, false) {} }.exceptionOrNull()
                assertNotNull(failure)
                assertTrue(f.files.reportPending(ready, ReportFormat.Markdown))
                val before = f.server.requestCount
                assertTrue(runCatching { f.files.export(ready, ReportFormat.Markdown, false) {} }.isFailure)
                assertEquals(before, f.server.requestCount)
                f.preflight("old", "1")
                f.enqueue(sampleStat("old"), sampleText("old"), sampleStat("old"))
                f.add(MockResponse().setResponseCode(403))
                assertTrue(runCatching { f.files.export(ready, ReportFormat.Markdown, true) {} }.isFailure)
                assertTrue(f.files.reportPending(ready, ReportFormat.Markdown))
                assertEquals(2, f.requests().count { it.method == "POST" })
            }
        }

    @Test
    fun longEditorPageBoundariesNeverSplitSurrogatesOrLineEndings() {
        val contents = listOf("a".repeat(8191) + "🪐" + "b".repeat(30_000), "a".repeat(8191) + "\r\n" + "b".repeat(8192))
        for (text in contents) {
            val blocks = mutableListOf<String>()
            var start = 0
            while (start < text.length) {
                val end = workspacePageEnd(text, start)
                val page = text.substring(start, end)
                assertFalse(page.last().isHighSurrogate())
                assertFalse(page.endsWith('\r'))
                blocks.add(page)
                start = end
            }
            assertEquals(text, blocks.joinToString(""))
        }
    }

    @Test
    fun previewSkipsWorkspaceFilesLargerThanMaxTextEditBytes() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val oversizedBytes = MAX_WORKSPACE_TEXT_EDIT_BYTES.toLong() + 1L
                val entry =
                    WorkspaceFileEntry(
                        name = "big.log",
                        path = "/work/big.log",
                        isDirectory = false,
                        sizeBytes = oversizedBytes,
                        mimeType = "text/plain",
                        provenance = WorkspaceFileProvenance(f.owner.server, "lab", f.owner.profile, null, "/work/big.log"),
                        sizeKnown = true,
                    )
                val ref =
                    WorkspaceFileReference(
                        entry = entry,
                        stat = WorkspaceFileStat("/work/big.log", oversizedBytes, null, "1", false),
                    )
                val doc = f.files.preview(ref, verify = {})
                assertTrue(doc.source == null)
                assertEquals(0, f.server.requestCount)
            }
        }
}
