package app.hermes.android

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class WorkspaceFileControllerTest {
    private suspend fun WorkspaceFileController.openBotFile(
        f: WorkspaceFixture,
        truncated: Boolean = false,
    ) {
        f.enqueue("""{"cwd":"/work"}""", sampleDirectory("/work"))
        start(null)
        awaitIdle()
        val entry = requireNotNull(folder.listing).entries.single()
        f.botDocument(partial = truncated)
        open(entry)
        awaitIdle()
        assertEquals("old", document?.draft)
    }

    @Test
    fun supersededDirectoryAndRouteEpochCannotReplaceTheCurrentView() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val page = f.controller(this)
                f.enqueue("""{"cwd":"/work"}""")
                f.add(MockResponse().setBody(sampleDirectory("/work")).setBodyDelay(350L, TimeUnit.MILLISECONDS))
                page.start(null)
                withTimeout(3_000) { while (f.server.requestCount < 2) delay(5) }
                f.enqueue(sampleManaged("/work", sampleEntry(SAMPLE_FILE, 3)))
                page.choose(FileArea.Managed)
                page.awaitIdle()
                delay(400)
                val initial = requireNotNull(page.folder.listing)
                assertEquals(FileArea.Managed, initial.entries.single().area)
                assertEquals(FileArea.Managed, page.folder.area)
                f.add(MockResponse().setBody(sampleManaged("/work")).setBodyDelay(250L, TimeUnit.MILLISECONDS))
                page.refresh()
                withTimeout(3_000) { while (f.server.requestCount < 4) delay(5) }
                f.network++
                page.awaitIdle()
                assertSame(initial, page.folder.listing)
                assertEquals(FILE_ROUTE_CHANGED, page.problem)
                assertEquals(4, f.server.requestCount)
                page.dispose()
            }
        }

    @Test
    fun dirtyBackRequiresExplicitDiscardAndFailedSaveRetainsTheExactDraft() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val page = f.controller(this)
                page.openBotFile(f)
                val previous = page.captureCopy()
                assertTrue(previous?.invoke() == true)
                val changes = "# 文档\n\n 🚀  \r\n"
                page.edit(changes)
                assertFalse(requireNotNull(previous).invoke())
                val draft = requireNotNull(page.document)
                page.formats()
                assertFalse(page.busy)
                page.back()
                assertEquals(FilePrompt.Discard, page.prompt)
                page.back()
                assertNull(page.prompt)
                val confirmation = FilePrompt.Overwrite(draft)
                page.ask(confirmation)
                f.network++
                page.confirm(confirmation) { page.save(draft) }
                assertEquals(FILE_ROUTE_CHANGED, page.problem)
                assertSame(draft, page.document)
                f.enqueue(sampleStat("old", "changed"))
                page.save(draft)
                page.awaitIdle()
                assertEquals(WORKSPACE_CHANGED, page.problem)
                assertEquals(changes, page.document?.draft)
                assertTrue(page.document?.dirty == true)
                page.back()
                assertEquals(FilePrompt.Discard, page.prompt)
                page.confirm(FilePrompt.Discard, page::closeDocument)
                assertNull(page.document)
                assertEquals("/work", page.folder.listing?.path)
                assertEquals(0, f.exitCount)
                page.back()
                assertEquals(1, f.exitCount)
                assertTrue(f.requests().all { it.method == "GET" })
                page.dispose()
            }
        }

    @Test
    fun savingReplacesTheEditorBasisAndAnOldClickCannotPublishThePreviousVersion() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val page = f.controller(this)
                page.openBotFile(f)
                f.preflight("old", "1")
                page.formats()
                page.awaitIdle()
                val stale = requireNotNull(page.document)
                assertTrue(stale.offered(ReportFormat.Markdown))
                page.edit("new")
                assertNull(page.document?.preflight)
                assertFalse(requireNotNull(page.document).canExport)
                f.save("old", "new")
                page.save(requireNotNull(page.document))
                page.awaitIdle()
                val saved = requireNotNull(page.document)
                assertEquals("new", saved.source?.text)
                assertFalse(saved.dirty)
                page.publish(FilePrompt.Publish(stale, ReportFormat.Markdown, false))
                assertFalse(page.busy)
                f.preflight("new")
                page.formats()
                page.awaitIdle()
                page.offer(ReportFormat.Markdown)
                val prompt = page.prompt as FilePrompt.Publish
                f.export("new", sampleReceipt("new"))
                val output = "/work/report-export/report.md"
                f.enqueue(sampleStat("new", "result", output))
                page.confirm(prompt) { page.publish(prompt) }
                page.awaitIdle()
                assertEquals("report.md", page.document?.output?.outputName)
                val published = requireNotNull(page.document)
                assertEquals("result", published.exportedFile?.stat?.stamp)
                f.enqueue(sampleStat("new", "overwritten", output))
                page.openOutput()
                page.awaitIdle()
                assertSame(published, page.document)
                assertEquals(WORKSPACE_CHANGED, page.problem)
                f.enqueue(sampleStat("new", "result", output), sampleText("new", output), sampleStat("new", "result", output))
                page.openOutput()
                page.awaitIdle()
                assertEquals(output, page.document?.file?.path)
                assertFalse(requireNotNull(page.document).editable)
                page.back()
                assertSame(published, page.document)
                assertTrue(page.items.isEmpty())
                assertEquals(2, f.requests().count { it.method == "POST" })
                page.dispose()
            }
        }

    @Test
    fun invalidUploadTicketAndStaleSelectionNeverBecomeWritesAfterRegrant() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val page = f.controller(this)
                f.enqueue(sampleManaged("/work", sampleEntry(SAMPLE_FILE, 3)))
                page.choose(FileArea.Managed)
                page.awaitIdle()
                val stale = requireNotNull(page.beginUpload())
                f.network++
                page.uploadResult(stale, null)
                assertNotNull(page.problem)
                assertNull(page.pendingUpload)
                val next = requireNotNull(page.beginUpload())
                page.uploadResult(stale, null)
                assertSame(next, page.pendingUpload)
                page.uploadResult(next, null)
                val row = requireNotNull(page.folder.listing).entries.single()
                page.startSelection(row)
                assertEquals(1, page.selected.size)
                f.access = false
                page.remove(listOf(row))
                page.dispose()
                f.access = true
                page.remove(listOf(row))
                assertFalse(page.current())
                assertEquals(1, f.server.requestCount)
            }
        }

    @Test
    fun sixPathsStayVisibleAfterPartialDeleteAndUnknownIsNeverAutomaticallyRetried() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val page = f.controller(this)
                f.enqueue(sampleManaged("/work"))
                page.choose(FileArea.Managed)
                page.awaitIdle()
                page.startSelection()
                val paths = (1..6).map { "/work/$it/report.md" }
                for (path in paths) {
                    val parent = requireNotNull(workspaceParentPath(path))
                    f.enqueue(sampleManaged(parent, sampleEntry(path, 3)))
                    page.openDirectory(parent)
                    page.awaitIdle()
                    page.toggle(requireNotNull(page.folder.listing).entries.single())
                }
                page.review()
                assertEquals(paths, page.selected.keys.toList())
                for ((index, path) in paths.take(5).withIndex()) {
                    f.enqueue(sampleManaged(requireNotNull(workspaceParentPath(path)), sampleEntry(path, 3)))
                    when (index) {
                        0 -> f.add(MockResponse().setResponseCode(409))
                        4 -> f.add(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
                        else -> f.enqueue("""{"ok":true,"path":"$path"}""")
                    }
                }
                f.enqueue(sampleManaged("/work/6", sampleEntry(paths.last(), 3)))
                page.remove(page.selected.values.toList())
                page.awaitIdle()
                assertTrue(page.reviewing)
                assertEquals(setOf(paths[0], paths[4], paths[5]), page.selected.keys)
                assertEquals(page.selected.keys, page.failures.keys)
                assertEquals(setOf(paths[4]), page.unknown)
                val before = f.server.requestCount
                page.remove(page.selected.values.toList())
                assertFalse(page.busy)
                f.network++
                assertEquals(before, f.server.requestCount)
                for (path in page.selected.keys) {
                    f.enqueue(sampleManaged(requireNotNull(workspaceParentPath(path)), sampleEntry(path, 3)))
                }
                page.verifySelection()
                page.awaitIdle()
                assertTrue(page.unknown.isEmpty())
                assertEquals(3, page.selected.size)
                assertEquals(5, f.requests().count { it.method == "DELETE" })
                page.dispose()
            }
        }

    @Test
    fun savedPhoneEditionKeepsItsSourceThroughReloadAndOnlyAppendsTheVerifiedVersion() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val markdown = "MEDIA:$SAMPLE_FILE"
                val row = SessionMessage("assistant", markdown, serverId = 8L)
                val item = f.tracker.recordMessage(f.source, "合成", markdown, messageId = 8L).single()
                f.message = ExpandedMessageResult.Loaded(row)
                val page = f.controller(this)
                f.botDocument()
                page.start(RouteFocus.File(item, false))
                page.awaitIdle()
                val text = "new body 🐳"
                page.edit(text)
                f.save("old", text)
                page.save(requireNotNull(page.document))
                page.awaitIdle()
                val edited = requireNotNull(page.document?.file?.artifact)
                assertTrue(edited.latest.edited)
                assertEquals(item.latest.contentHash, edited.latest.originHash)
                assertEquals(2, edited.latestVersionNumber)
                assertEquals(phoneTextDigest(text), edited.latest.contentHash)
                assertFalse(f.tracker.setDismissed(item, true))
                assertTrue(f.tracker.observe(f.source, "合成", mapHistory(listOf(row))) { true }.isEmpty())
                val persisted = ArtifactDiscoveryTracker(f.discoveryPrefs, f.owner.account)
                val copy = requireNotNull(persisted.get(f.source, item.slug))
                assertEquals(edited, copy)
                assertFalse(
                    f.discoveryPrefs.all
                        .toString()
                        .contains(text),
                )
                f.enqueue(sampleStat(text, "wrong"))
                assertTrue(runCatching { f.files.locate(copy) {} }.isFailure)
                f.enqueue(sampleStat(text, "2"), sampleText("bad body 🐳"), sampleStat(text, "2"))
                val sameSize = f.files.locate(copy) {}
                assertTrue(runCatching { f.files.preview(sameSize, {}) }.isFailure)
                f.enqueue(sampleStat(text, "2"), sampleText(text), sampleStat(text, "2"))
                assertEquals(text, f.files.preview(f.files.locate(copy) {}, {}).draft)
                f.message = ExpandedMessageResult.Hidden
                page.insert()
                page.awaitIdle()
                assertTrue(f.drafts.isEmpty())
                f.message = ExpandedMessageResult.Loaded(row)
                f.enqueue(sampleStat(text, "2"))
                page.insert()
                page.awaitIdle()
                assertEquals(listOf("@file:$SAMPLE_FILE"), f.drafts)
                assertEquals(1, f.exitCount)
                assertEquals(1, f.requests().count { it.method == "POST" })
                page.dispose()
            }
        }

    @Test
    fun sectionEditingNeverDropsTheRestOfTheDocumentOrSplitsCharacterPairs() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val page = f.controller(this)
                page.openBotFile(f)
                val first = "x".repeat(8191)
                val tail = "z".repeat(2048)
                for (pair in listOf("🚀", "\r\n")) {
                    val complete = first + pair + "a".repeat(8189) + "\n" + tail
                    val doc = requireNotNull(page.document).edit(complete)
                    assertEquals(first.length, doc.section.end)
                    val middle = doc.move(true)
                    assertEquals(first.length, middle.section.start)
                    assertEquals(complete.length - tail.length, middle.section.end)
                    val changed = middle.replaceSection("正文$pair")
                    assertEquals(first + "正文$pair" + tail, changed.draft)
                    val back = changed.move(true).move(false)
                    assertEquals(changed, back)
                    assertEquals(first, back.move(false).draft.take(first.length))
                    val removed = back.replaceSection("").move(true)
                    assertEquals(first + tail, removed.draft)
                    assertEquals(first.length, removed.section.start)
                    assertEquals(0, removed.move(false).section.start)
                }
                page.dispose()
            }
        }

    @Test
    fun workspaceDraftContainsExactlyOneNativeReference() {
        assertEquals("@file:/work/file.md", workspaceDraftReference("/work/file.md"))
        for (path in listOf("/work/new report.md", "/work/clip(1).png", "/work/name:123-456", "/work/note.")) {
            assertEquals("@file:`$path`", workspaceDraftReference(path))
        }
        assertEquals("@file:\"/work/o`ne.txt\"", workspaceDraftReference("/work/o`ne.txt"))
        for (path in listOf("/work/x @file:/y", "/work/\nnext", "/work/a'`\".txt", "/work/../a", "file:///work/a")) {
            assertNull(path, workspaceDraftReference(path))
        }
    }

    @Test
    fun truncatedAndStaleArtifactNeverEnterWriteOrDraftActions() =
        runBlocking {
            WorkspaceFixture().use { f ->
                val page = f.controller(this)
                page.openBotFile(f, truncated = true)
                page.edit("partial")
                assertFalse(requireNotNull(page.document).dirty)
                page.formats()
                assertNull(page.document?.preflight)
                page.closeDocument()
                val stale = f.tracker.recordMessage(f.source, "合成", "MEDIA:$SAMPLE_FILE", messageId = 1L).single()
                val valid = f.tracker.recordMessage(f.source, "合成", "MEDIA:$SAMPLE_FILE", messageId = 2L).single()
                page.showArtifacts()
                val before = f.server.requestCount
                page.openArtifact(stale)
                page.dismissArtifact(stale)
                assertTrue(valid.isCardVisible)
                assertEquals(FILE_SOURCE_CHANGED, page.problem)
                assertEquals(before, f.server.requestCount)
                assertTrue(f.drafts.isEmpty())
                page.dispose()
            }
        }
}
