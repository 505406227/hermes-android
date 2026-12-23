package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceFileTest {
    private suspend fun withWorkspaceServer(block: suspend (MockWebServer, WorkspaceFileClient) -> Unit) {
        val http = OkHttpClient.Builder().build()
        MockWebServer().use { server ->
            server.start()
            val origin = server.url("/")
            val client = WorkspaceFileClient(origin, http, serverLabel = "测试工作站")
            try {
                block(server, client)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun libraryArtifactIndexLiftsApiFilesAndApiFsBlockWhileKeepingDangerousSchemesBlocked() {
        val apiFileUrl = "https://hermes.example.com/api/files/download?path=%2Fwork%2Freport.pdf"
        val apiFsUrl = "https://hermes.example.com/api/fs/download?path=%2Fwork%2Fchart.png"
        assertEquals(apiFileUrl, isSafeLibraryHttpsUrl(apiFileUrl))
        assertEquals(apiFsUrl, isSafeLibraryHttpsUrl(apiFsUrl))
        assertTrue(isWorkspaceApiFileUrl(apiFileUrl))
        assertTrue(isWorkspaceApiFileUrl(apiFsUrl))
        assertTrue(isWorkspaceApiFileUrl("/p/rose/api/files/read?path=README.md"))
        assertFalse(isWorkspaceApiFileUrl("/api/files/../etc/passwd"))
        assertFalse(isWorkspaceApiFileUrl("https://hermes.example.com/api/files/read?token=secret123"))

        // Still blocks credentials, traversal, secret query tokens, and dangerous schemes.
        assertNull(isSafeLibraryHttpsUrl("https://user:pass@hermes.example.com/api/files/read"))
        assertNull(isSafeLibraryHttpsUrl("https://hermes.example.com/api/files/read?token=secret123"))
        assertNull(isSafeLibraryHttpsUrl("https://hermes.example.com/api/files/../secret"))
        assertNull(isSafeLibraryHttpsUrl("javascript:alert(1)"))
        assertNull(isSafeLibraryHttpsUrl("file:///etc/passwd"))

        // Sanitizer preserves safe /api/files HTTPS URLs instead of redacting them.
        val cleaned = sanitizeLibraryTextPayload("查看报告 $apiFileUrl")
        assertTrue(apiFileUrl in cleaned)

        // Indexing a workspace file artifact persists cleanly and survives reload.
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val index = LibraryArtifactIndex(prefs, "acct-1")
        val indexed =
            index.indexWorkspaceFileArtifact(
                profile = "rose",
                sessionId = "sess-1",
                sessionTitle = "季度汇报",
                path = "/workspace/reports/q4.md",
                fileName = "q4.md",
                mimeType = "text/markdown",
                sizeBytes = 2048L,
                serverLabel = "研发主机",
                timestampMs = 5000L,
            )
        assertNotNull(indexed)
        assertTrue(indexed!!.payloadText.startsWith("workspace:"))
        val reopened = LibraryArtifactIndex(prefs, "acct-1").all()
        assertEquals(1, reopened.size)
        assertEquals("q4.md", reopened.single().title)
        assertTrue(reopened.single().subtitle.contains("研发主机"))
    }

    @Test
    fun projectPathSupportsMetadataChildWriteAndRenamePayloads() {
        val rawProject =
            JSONObject()
                .put("id", "proj-1")
                .put("slug", "demo")
                .put("name", "Demo")
                .put("archived", false)
                .put("created_at", 100L)
                .put("primary_path", "/work/demo")
                .put(
                    "folders",
                    JSONArray().put(
                        JSONObject()
                            .put("path", "/work/demo")
                            .put("label", "Demo")
                            .put("is_primary", true),
                    ),
                )
        val project = requireNotNull(rawProject.projectRecord("rose"))
        val folder = requireNotNull(project.primary)
        val root = ProjectPath.root(project, folder)
        val listingJson =
            JSONObject()
                .put("profile", "rose")
                .put("path", "/work/demo")
                .put(
                    "entries",
                    JSONArray().put(
                        JSONObject()
                            .put("profile", "rose")
                            .put("name", "AGENTS.md")
                            .put("path", "/work/demo/AGENTS.md")
                            .put("isDirectory", false)
                            .put("size", 512)
                            .put("mtimeMs", 1_700_000_000_000L)
                            .put("mimeType", "text/markdown"),
                    ),
                )
        val entries = root.list(listingJson)
        assertEquals(1, entries.size)
        val agentsFile = entries.single()
        assertTrue(agentsFile.instructions)
        assertEquals(512L, agentsFile.sizeBytes)
        assertEquals("text/markdown", agentsFile.mimeType)

        val writePayload = agentsFile.writeTextPayload("# Updated rules\n")
        assertEquals("/work/demo/AGENTS.md", writePayload.getString("path"))
        assertEquals("# Updated rules\n", writePayload.getString("text"))

        val renamePayload = agentsFile.renamePayload("HERMES.md")
        assertEquals("/work/demo/AGENTS.md", renamePayload.getString("from"))
        assertEquals("/work/demo/HERMES.md", renamePayload.getString("to"))
        assertEquals("HERMES.md", renamePayload.getString("new_name"))

        val provenance = agentsFile.toWorkspaceProvenance("https://hermes.local/", "Lab", "sess-42")
        assertEquals("rose", provenance.profile)
        assertEquals("sess-42", provenance.sessionId)
        assertEquals("/work/demo/AGENTS.md", provenance.path)
    }

    @Test
    fun workspaceFileClientExercisesFullFilesAndFsCrudEndpoints() =
        runTest {
            withWorkspaceServer { server, client ->
                // 1. GET /api/files
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "path": "/workspace",
                          "root": "/workspace",
                          "locked_root": "/workspace",
                          "can_change_path": false,
                          "entries": [
                            {"name": "src", "path": "/workspace/src", "is_directory": true, "mtime": 1.0, "size": null},
                            {"name": "notes.md", "path": "/workspace/notes.md", "is_directory": false, "size": 42, "mtime": 2.0, "mime_type": "text/markdown"}
                          ]
                        }""",
                    ),
                )
                // 2. GET /api/fs/list
                server.enqueue(
                    MockResponse().setBody(
                        """{"entries":[{"name":"Main.kt","path":"/workspace/src/Main.kt","isDirectory":false}]}""",
                    ),
                )
                // 3. GET /api/fs/read-text
                server.enqueue(
                    MockResponse().setBody(
                        """{"path":"/workspace/notes.md","text":"hello world","binary":false,"truncated":false,"byteSize":11}""",
                    ),
                )
                // 4. POST /api/fs/write-text
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"path":"/workspace/notes.md","byteSize":16}""",
                    ),
                )
                // 5. POST /api/fs/rename
                server.enqueue(MockResponse().setBody("""{"ok":true,"path":"/workspace/summary.md"}"""))
                // 6. GET /api/fs/stat
                server.enqueue(
                    MockResponse().setBody(
                        """{"path":"/workspace/summary.md","size":16,"mtimeMs":3000,"stamp":"v2","isDirectory":false,"mimeType":"text/markdown"}""",
                    ),
                )
                // 7. POST /api/files/mkdir
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"path":"/workspace/exports","entry":{"name":"exports","path":"/workspace/exports","is_directory":true,"size":null}}""",
                    ),
                )
                // 8. POST /api/files/upload-stream
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"path":"/workspace/exports/photo.png","entry":{"name":"photo.png","path":"/workspace/exports/photo.png","is_directory":false,"size":4,"mtime":2.0,"mime_type":"image/png"}}""",
                    ),
                )
                // 9. GET /api/fs/download
                server.enqueue(
                    MockResponse()
                        .addHeader("Content-Type", "image/png")
                        .addHeader("Content-Disposition", "attachment; filename*=UTF-8''photo.png")
                        .setBody(okio.Buffer().write(byteArrayOf(1, 2, 3, 4))),
                )
                // 10. DELETE /api/files (batch delete: 1 ok, 1 error)
                server.enqueue(MockResponse().setBody("""{"ok":true,"path":"/workspace/a.txt"}"""))
                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"protected"}"""))
                // 11. Report export preflight + export
                server.enqueue(
                    MockResponse().setBody(
                        """{"formats":{"docx":{"available":true},"pdf":{"available":false,"reason":"libreoffice_missing"},"md":{"available":true}}}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"out_dir":"/workspace/summary-export","snapshot_sha256":"${phoneTextDigest(
                            "# Title",
                        )}","formats":{"docx":{"available":true}},"outputs":{"docx":{"verified":true,"path":"/workspace/summary-export/summary.docx"}},"requested":["docx"]}""",
                    ),
                )

                val listed = client.listFiles("rose", "/workspace")
                assertEquals("/workspace", listed.path)
                assertNull(listed.parentPath) // locked at /workspace
                assertEquals(2, listed.entries.size)
                assertEquals("测试工作站", listed.entries[0].provenance.displayServer)
                val req1 = server.takeRequest()
                assertEquals("GET", req1.method)
                assertTrue(req1.path!!.startsWith("/api/files?"))
                assertFalse(req1.path!!.contains("search=")) // Search is local and keeps private queries on the phone.
                assertEquals("notes.md", filterAndSortWorkspaceEntries(listed.entries, query = "notes").single().name)
                assertEquals(FileArea.Managed, listed.entries.first().area)
                assertEquals(2000L, listed.entries.last().modifiedAtMs)

                val fsListed = client.listFs("rose", "/workspace/src")
                assertEquals("/workspace", fsListed.parentPath)
                assertEquals("Main.kt", fsListed.entries.single().name)
                assertFalse(fsListed.entries.single().sizeKnown)
                assertEquals(FileArea.Workspace, fsListed.entries.single().area)
                assertTrue(server.takeRequest().path!!.startsWith("/api/fs/list?"))

                val content = client.readText("rose", "/workspace/notes.md")
                assertEquals("hello world", content.text)
                assertFalse(content.binary)
                assertTrue(server.takeRequest().path!!.startsWith("/api/fs/read-text?"))

                val written = client.writeText("rose", "/workspace/notes.md", "hello hermes 123", "s-1")
                assertEquals(16L, written.sizeBytes)
                assertEquals("/workspace/notes.md", written.path)
                val writeReq = server.takeRequest()
                assertEquals("POST", writeReq.method)
                assertTrue(writeReq.path!!.startsWith("/api/fs/write-text?"))
                val saved = JSONObject(writeReq.body.readUtf8())
                assertEquals("hello hermes 123", saved.getString("content"))
                assertEquals("s-1", saved.getString("session_id"))
                assertFalse(saved.has("text"))

                val renamed = client.rename("rose", "/workspace/notes.md", "/workspace/summary.md")
                assertEquals("/workspace/summary.md", renamed)
                val rename = server.takeRequest()
                assertEquals("POST", rename.method)
                val moved = JSONObject(rename.body.readUtf8())
                assertEquals("/workspace/notes.md", moved.getString("path"))
                assertEquals("summary.md", moved.getString("name"))
                assertEquals(2, moved.length())

                val stat = client.stat("rose", "/workspace/summary.md", sessionId = "s-1")
                assertEquals(16L, stat.sizeBytes)
                assertEquals("v2", stat.stamp)
                assertTrue(server.takeRequest().path!!.contains("session_id=s-1"))

                val mkdirPath = client.makeDirectory("rose", "/workspace", "exports")
                assertEquals("/workspace/exports", mkdirPath)
                val mkdir = server.takeRequest()
                assertTrue(mkdir.path!!.startsWith("/api/files/mkdir?"))
                assertEquals(mkdirPath, JSONObject(mkdir.body.readUtf8()).getString("path"))

                val uploaded =
                    client.uploadFile(
                        profile = "rose",
                        directoryPath = "/workspace/exports",
                        fileName = "photo.png",
                        bytes = byteArrayOf(1, 2, 3, 4),
                        mimeType = "image/png",
                    )
                assertEquals("/workspace/exports/photo.png", uploaded.path)
                val upReq = server.takeRequest()
                assertEquals("POST", upReq.method)
                assertTrue(upReq.headers["Content-Type"]!!.startsWith("multipart/form-data"))

                assertTrue(upReq.path!!.startsWith("/api/files/upload-stream?"))
                val multipart = upReq.body.readUtf8()
                assertTrue(multipart.contains("/workspace/exports/photo.png"))
                assertTrue(multipart.contains("name=\"overwrite\""))
                assertTrue(multipart.contains("false"))
                assertTrue(multipart.contains("filename=\"photo.png\""))

                var downloaded: ByteArray? = null
                client.streamDownload("rose", "/workspace/exports/photo.png", FileArea.Workspace, "s-1", 4, {}) {
                    downloaded = it.readBytes()
                }
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), downloaded)
                assertTrue(server.takeRequest().path!!.startsWith("/api/fs/download?"))

                val batch =
                    client.deleteBatch(
                        profile = "rose",
                        paths = listOf("/workspace/a.txt", "/workspace/locked.txt"),
                        lockedRoot = "/workspace",
                    )
                assertEquals(listOf("/workspace/a.txt"), batch.deletedPaths)
                assertEquals("没有操作权限。请核对目录和 Bot。", batch.failedPaths["/workspace/locked.txt"])
                assertTrue(batch.unconfirmedPaths.isEmpty())
                val deleted = server.takeRequest()
                assertEquals("DELETE", deleted.method)
                val removal = JSONObject(deleted.body.readUtf8())
                assertEquals("/workspace/a.txt", removal.getString("path"))
                assertFalse(removal.getBoolean("recursive"))
                server.takeRequest()

                val preflight = client.reportPreflight("rose", "/workspace/summary.md", "s-1")
                assertTrue(preflight.supported)
                assertTrue(preflight.formats.first { it.format == "docx" }.available)
                assertFalse(preflight.formats.first { it.format == "pdf" }.available)
                assertEquals("服务端缺少 LibreOffice", preflight.formats.first { it.format == "pdf" }.reason)
                val query = requireNotNull(server.takeRequest().requestUrl)
                assertEquals("/api/fs/export-report/preflight", query.encodedPath)
                assertEquals("/workspace/summary.md", query.queryParameter("path"))
                assertEquals("s-1", query.queryParameter("session_id"))

                val source = WorkspaceFileTextContent("/workspace/summary.md", "# Title", false, false, 7L)
                val exported = client.exportReport("rose", source, ReportFormat.Word, "s-1")
                assertEquals("summary.docx", exported.outputName)
                assertEquals(phoneTextDigest("# Title"), exported.snapshotDigest)
                val post = server.takeRequest()
                assertEquals("POST", post.method)
                val report = JSONObject(post.body.readUtf8())
                assertEquals("# Title", report.getString("content"))
                assertEquals("s-1", report.getString("session_id"))
                assertEquals("docx", report.getJSONArray("formats").getString(0))
            }
        }

    @Test
    fun pathValidatorsAndFilteringPreventTraversalAndSortCleanly() {
        assertFalse(isSafeWorkspaceLeafName("../escape"))
        assertFalse(isSafeWorkspaceLeafName("a/b"))
        assertFalse(isSafeWorkspaceLeafName("a\\b"))
        assertFalse(isSafeWorkspaceLeafName(".."))
        assertTrue(isSafeWorkspaceLeafName("report_v2.md"))
        assertFalse(isValidWorkspaceRemotePath("/work/../etc/passwd"))
        assertTrue(isValidWorkspaceRemotePath("/work/reports/q4.md"))

        // lockedRoot prefix-collision guard: "/work-other/file" must NEVER match lockedRoot="/work"
        assertNull(workspaceParentPath("/work-other/file", lockedRoot = "/work"))
        assertNull(workspaceParentPath("/work-other/sub/file", lockedRoot = "/work"))
        assertNull(workspaceParentPath("/work", lockedRoot = "/work"))
        assertEquals("/work", workspaceParentPath("/work/file.txt", lockedRoot = "/work"))
        assertEquals("/work/sub", workspaceParentPath("/work/sub/file.txt", lockedRoot = "/work"))

        val prov = WorkspaceFileProvenance("https://example.com/", "Prod", "rose", null, "/work/a")
        val entries =
            listOf(
                WorkspaceFileEntry(".hidden", "/work/.hidden", false, 10, 300, provenance = prov),
                WorkspaceFileEntry("AGENTS.md", "/work/AGENTS.md", false, 50, 200, provenance = prov),
                WorkspaceFileEntry("z_file.txt", "/work/z_file.txt", false, 999, 100, provenance = prov),
                WorkspaceFileEntry("sub", "/work/sub", true, 0, 50, provenance = prov),
            )
        // Directories first; hidden files skipped except rule files like .hermes.md/AGENTS.md.
        val sorted = filterAndSortWorkspaceEntries(entries, sortOrder = WorkspaceFileSortOrder.NAME_ASC, showHidden = false)
        assertEquals(listOf("sub", "AGENTS.md", "z_file.txt"), sorted.map { it.name })
        val bySize = filterAndSortWorkspaceEntries(entries, sortOrder = WorkspaceFileSortOrder.SIZE_DESC, showHidden = true)
        assertEquals(listOf("sub", "z_file.txt", "AGENTS.md", ".hidden"), bySize.map { it.name })
    }

    @Test
    fun artifactDiscoveryTrackerEnforcesCapsDismissUntilRewrittenAndPersistence() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        var now = 1_000L
        val tracker =
            ArtifactDiscoveryTracker(prefs, accountKey = "acct-main", clock = {
                now += 10L
                now
            })
        val scope = ArtifactSession("acct-main", "https://hermes.example.com", "rose", "s-1")

        val toolV1 =
            Part.Tool(
                callId = "t1",
                name = "write_file",
                status = "completed",
                preview = "",
                result = """{"resolved_path":"/workspace/plan.md","bytes_written":120,"digest":"hash-v1","verified":true}""",
                durationMs = 1L,
                failed = false,
                serverMessageId = 10L,
            )
        val md =
            """
            已生成计划，请查看 [下载计划](/api/files/download?path=%2Fworkspace%2Fplan.md)
            MEDIA:/workspace/chart.png
            参考文档：[官网](https://nousresearch.com/docs)
            """.trimIndent()

        val found =
            tracker.recordMessage(
                scope = scope,
                serverLabel = "主工作站",
                markdown = md,
                toolParts = listOf(toolV1),
                messageId = 10L,
            )
        assertTrue(found.size >= 3)
        val planSlug = computeArtifactSlug("/workspace/plan.md")
        val planV1 = requireNotNull(tracker.get(scope, planSlug))
        assertEquals(1, planV1.latestVersionNumber)
        assertTrue(planV1.isCardVisible)
        assertTrue(planV1.provenanceSummary.contains("主工作站"))
        assertTrue(planV1.provenanceSummary.contains("rose"))

        // Dismiss the card; reload from SharedPreferences -> must STAY dismissed across restarts!
        assertTrue(tracker.setDismissed(planV1, true))
        val reloaded =
            ArtifactDiscoveryTracker(prefs, accountKey = "acct-main", clock = {
                now += 10L
                now
            })
        val afterRestart = requireNotNull(reloaded.get(scope, planSlug))
        assertFalse(afterRestart.isCardVisible)
        assertTrue(reloaded.visibleDiscoveryCards(scope).none { it.slug == planSlug })

        // Replaying the exact same hash must NOT resurrect the dismissed card or bump version.
        reloaded.recordMessage(
            scope = scope,
            serverLabel = "主工作站",
            markdown = "",
            toolParts = listOf(toolV1),
            messageId = 10L,
        )
        assertFalse(reloaded.get(scope, planSlug)!!.isCardVisible)
        assertEquals(1, reloaded.get(scope, planSlug)!!.latestVersionNumber)

        // Agent rewrites plan.md with a new digest -> version bumps to v2 and card resurfaces!
        val toolV2 =
            toolV1.copy(
                callId = "t2",
                result = """{"resolved_path":"/workspace/plan.md","bytes_written":240,"digest":"hash-v2","verified":true}""",
                serverMessageId = 11L,
            )
        reloaded.recordMessage(
            scope = scope,
            serverLabel = "主工作站",
            markdown = "",
            toolParts = listOf(toolV2),
            messageId = 11L,
        )
        val planV2 = requireNotNull(reloaded.get(scope, planSlug))
        assertEquals(2, planV2.latestVersionNumber)
        assertEquals(2, planV2.versions.size)
        assertTrue(planV2.isCardVisible)

        // Verify 20-version cap per artifact
        for (v in 3..25) {
            val toolN =
                toolV1.copy(
                    callId = "t$v",
                    result = """{"resolved_path":"/workspace/plan.md","bytes_written":${v * 10},"digest":"hash-v$v","verified":true}""",
                    serverMessageId = v.toLong(),
                )
            reloaded.recordMessage(scope, "主工作站", "", listOf(toolN), v.toLong())
        }
        val cappedVersions = requireNotNull(reloaded.get(scope, planSlug))
        assertEquals(MAX_VERSIONS_PER_ARTIFACT, cappedVersions.versions.size)
        assertEquals(25, cappedVersions.latestVersionNumber)
        assertEquals(6, cappedVersions.versions.first().versionNumber)

        // Verify 24-artifact cap per session
        val manyCandidates =
            (1..30).map { i ->
                DiscoveredArtifactCandidate(
                    slug = "artifact-$i",
                    title = "file-$i.txt",
                    kind = ArtifactFilterKind.FILE,
                    sourceKind = ArtifactSourceKind.TOOL_OUTPUT,
                    path = "/workspace/file-$i.txt",
                    contentHash = "h-$i",
                )
            }
        reloaded.recordCandidates(scope.copy(sessionId = "s-cap"), "主工作站", manyCandidates)
        assertEquals(MAX_ARTIFACTS_PER_SESSION, reloaded.artifactsForSession(scope.copy(sessionId = "s-cap")).size)

        // Account isolation: another account sees zero tracked artifacts.
        val otherAccount = ArtifactDiscoveryTracker(prefs, accountKey = "acct-other")
        assertTrue(otherAccount.allTrackedArtifacts(allowed = { true }).isEmpty())
    }

    @Test
    fun apiFileQueryPathsProduceDistinctSlugsAndDeduplicateWithToolOutputs() {
        val tool =
            Part.Tool(
                callId = "tw1",
                name = "write_file",
                status = "completed",
                preview = "",
                result = """{"resolved_path":"/workspace/a.md","bytes_written":50,"digest":"d-a","verified":true}""",
                durationMs = 1L,
                failed = false,
                serverMessageId = 30L,
            )
        val md =
            """
            [文件 A](/api/fs/download?path=%2Fworkspace%2Fa.md)
            [文件 B](/api/fs/download?path=%2Fworkspace%2Fb.md)
            ![图 C](/api/fs/download?path=%2Fworkspace%2Fc.png)
            ![图 D](/api/fs/download?path=%2Fworkspace%2Fd.png)
            """.trimIndent()
        val items = discoverArtifactsFromMessage(md, toolParts = listOf(tool), messageId = 30L)
        // a.md tool output + a.md link deduplicate to 1 slug; b.md, c.png, d.png are all distinct!
        assertEquals(4, items.size)
        assertEquals(4, items.map { it.slug }.toSet().size)
        val slugA = computeArtifactSlug("/workspace/a.md")
        val slugB = computeArtifactSlug("/workspace/b.md")
        assertTrue(slugA != slugB)
        assertEquals(ArtifactSourceKind.TOOL_OUTPUT, items.single { it.slug == slugA }.sourceKind)
        assertEquals("/workspace/b.md", items.single { it.slug == slugB }.path)
    }

    @Test
    fun writeNetworkFailureMarksMaybeAcceptedAndNotRetryable() =
        runTest {
            withWorkspaceServer { server, client ->
                server.enqueue(
                    MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START),
                )
                try {
                    client.writeText("rose", "/workspace/notes.md", "updated")
                    assertTrue("Expected ApiException", false)
                } catch (err: ApiException) {
                    assertTrue(err.maybeAccepted)
                    assertFalse(err.retryable)
                }
            }
        }
}
