package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtifactBoundaryTest {
    @get:Rule val files = TemporaryFolder()
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val owner = TaskOwner("https://a.example", "local-one", 1, 1L, "rose", 2L, 3L to 4L)
    private val source = owner.artifactScope("s1")
    private val other = owner.copy(profile = "lily")
    private val otherServer = owner.copy(server = "https://b.example")
    private val text = "MEDIA:/workspace/plan.md"
    private val plan = computeArtifactSlug("/workspace/plan.md")
    private val index = ArtifactDiscoveryTracker(prefs, source.account)

    @Test
    fun samePathSameIdAndDifferentFilesStaySeparateThroughRestartSearchAndRevocation() {
        val first = index.recordMessage(source, "one", text, messageId = 8L).single()
        assertTrue(index.setDismissed(first, true))
        val two = other.artifactScope("s1")
        val three = otherServer.artifactScope("s1")
        index.recordMessage(two, "two", text + "\nMEDIA:/workspace/note.md", messageId = 8L)
        index.recordMessage(three, "three", text, messageId = 9L)
        assertTrue(index.recordMessage(source.copy(account = "different"), "other", text).isEmpty())
        assertTrue(index.recordMessage(source.copy(sessionId = "mo-bot/lily/s1"), "", text).isEmpty())
        val new = index.recordMessage(two, "two", text, messageId = 10L).single()
        assertTrue(index.current(new, other))
        assertFalse(index.current(new, owner))
        assertFalse(index.current(new, otherServer))
        assertFalse(index.current(new.copy(scope = source), owner))
        val loaded = ArtifactDiscoveryTracker(prefs, source.account)
        assertTrue(loaded.visibleDiscoveryCards(source).isEmpty())
        assertEquals(
            1,
            loaded
                .artifactsForSession(source)
                .single()
                .versions.size,
        )
        assertEquals(
            setOf(8L, 10L),
            loaded
                .get(two, plan)!!
                .versions
                .map { it.messageId }
                .toSet(),
        )
        assertEquals("three", loaded.get(three, plan)!!.serverLabel)
        assertEquals(2, loaded.visibleDiscoveryCards(two).size)
        assertTrue(loaded.allTrackedArtifacts({ it.ownedBy(owner) }, query = "note").isEmpty())
        assertEquals(1, loaded.allTrackedArtifacts({ it.ownedBy(other) }, query = "note").size)
        assertNull(loaded.get(two.copy(account = "wrong"), plan))
        assertFalse(loaded.setDismissed(new, true))
        val before = loaded.get(two, plan)!!
        val rewrite = loaded.recordMessage(two, "two", text, messageId = 11L).single()
        assertFalse(loaded.setDismissed(before, true))
        assertSame(rewrite, loaded.get(two, plan))
        loaded.removeSessions(source.server, source.profile, setOf("s1"))
        assertNull(loaded.get(source, plan))
        assertSame(rewrite, loaded.get(two, plan))
        loaded.retainProfiles(source.server, setOf("rose"))
        val reopened = ArtifactDiscoveryTracker(prefs, source.account)
        assertTrue(reopened.artifactsForSession(two).isEmpty())
        assertEquals(three, reopened.allTrackedArtifacts({ true }).single().scope)
        reopened.revoke(three.server, three.profile, null)
        assertNull(reopened.get(three, plan))
    }

    @Test
    fun readingHistoryDoesNotTurnAnOldWriteIntoANewVersion() =
        runTest {
            fun row(id: Long) = ChatMsg("assistant", listOf(Part.Text(text)), serverId = id, sentAt = id)
            val rows = listOf(row(8L), row(9L))
            val update = index.observe(source, "", rows) { true }.single()
            assertEquals(2, update.latestVersionNumber)
            assertTrue(index.setDismissed(update, true))
            val revision = index.revision
            assertTrue(index.observe(source, "", listOf(row(1L)) + rows) { true }.isEmpty())
            assertEquals(revision, index.revision)
            assertFalse(index.get(source, plan)!!.isCardVisible)
            var gate = true
            val changed = index.observe(source, "", listOf(row(10L))) { gate.also { gate = false } }
            assertTrue(changed.isEmpty())
            assertFalse(index.get(source, plan)!!.isCardVisible)
            val next = index.observe(source, "", rows + row(10L)) { true }.single()
            assertEquals(3, next.latestVersionNumber)
            assertTrue(next.isCardVisible)
            val fake = listOf(row(11L).copy(role = "user"), row(12L).copy(serverId = null), row(13L).copy(completedReply = false))
            assertTrue(index.observe(source, "", fake) { true }.isEmpty())
        }

    @Test
    fun profileAndSessionInLinksCannotPointAtAnotherFileOwner() {
        val links =
            listOf(
                "/p/lily/api/fs/download?path=/a",
                "/api/fs/download?path=/a&profile=lily",
                "/api/fs/download?path=/a&session_id=s2",
                "/api/fs/download?path=/a&path=/b",
                "/api/fs/download?path=/a&ticket=temporary",
                "https://b.example/api/fs/download?path=/a",
                "//b.example/api/files/download?path=/a",
            )
        for (url in links) {
            assertTrue(url, index.recordMessage(source, "", "[file]($url)").isEmpty())
        }
        val valid = "[bot](/p/rose/api/fs/download?path=/a&session_id=s1)\n[host](/api/files/download?path=/a)"
        val matches = index.recordMessage(source, "", valid)
        assertEquals(setOf(FileArea.Workspace, FileArea.Managed), matches.map { it.area }.toSet())
        assertEquals(2, matches.map { it.slug }.distinct().size)
        assertTrue(matches.all { it.url == null })
        assertTrue(computeArtifactSlug("/Report.md") != computeArtifactSlug("/report.md"))
    }

    @Test
    fun oldMixedVersionsAreNeverAssignedToTheLastBot() {
        val legacy = botPreferencePrefix(source.account) + "tracked_artifacts_v1"
        val old =
            """[{"session_id":"s1","artifacts":[{"slug":"plan","profile":"rose","origin":"https://a.example",""" +
                """"versions":[{"v":1,"hash":"other"},{"v":2,"hash":"latest"}]}]}]"""
        prefs.edit().putString(legacy, old).apply()
        val loaded = ArtifactDiscoveryTracker(prefs, source.account)
        assertTrue(loaded.allTrackedArtifacts({ true }).isEmpty())
        loaded.recordMessage(source, "", text, messageId = 8L)
        assertEquals(1, loaded.get(source, plan)!!.latestVersionNumber)
        assertEquals(old, prefs.getString(legacy, null))
    }

    @Test
    fun aForeignOrTruncatedToolAndANegativeReceiptCannotPublishAFile() {
        val part = Part.Tool("tool", "write_file", "completed", "", """{"path":"/a","verified":true}""", 1L, false)
        val denied =
            listOf(
                part.copy(truncated = true),
                part.copy(device = ToolDevice.Phone),
                part.copy(awaitsDevice = true),
                part.copy(result = """{"path":"/a","ok":false}"""),
                part.copy(result = """{"path":"/a","error":"failure"}"""),
                part.copy(result = """{"path":"/a","verified":"true"}"""),
            )
        for (row in denied) assertTrue(index.recordMessage(source, "", "", listOf(row)).isEmpty())
    }

    @Test
    fun historyApplicationAndToolPairingNeverCrossOrStampPriorOwnerRows() =
        runTest {
            val session =
                SessionState("s1").apply {
                    botProfile = "rose"
                    sessionId = "s1"
                    messages =
                        listOf(
                            ChatMsg("assistant", listOf(Part.Text("MEDIA:/workspace/old.md")), serverId = 2L, sourceOwner = null),
                            ChatMsg("assistant", listOf(Part.Text("MEDIA:/workspace/gen1.md")), serverId = 3L, sourceOwner = ""),
                        )
                }
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val library = LibraryArtifactIndex(device, source.account)
            val tracker = ArtifactDiscoveryTracker(device, source.account)
            library.retainProfiles(emptySet(), setOf("rose"))
            library.verifiedProfiles(setOf("rose"))
            val gen2 = requireNotNull(library.sourceOwner("rose")).also { assertTrue(it.isNotEmpty()) }
            val key = profileSessionKey("rose", "s1")
            val incoming = SessionMessage("assistant", "MEDIA:/workspace/new.md", serverId = 10L).withSourceOwner(gen2, key)
            session.applyLatestPage(HistoryPage(listOf(incoming), hasMore = true))
            assertNull(session.messages.first { it.serverId == 2L }.sourceOwner)
            assertEquals("", session.messages.first { it.serverId == 3L }.sourceOwner)
            assertEquals(gen2, session.messages.first { it.serverId == 10L }.sourceOwner)

            val discovered = tracker.observe(source, "local", session.messages) { true }.single()
            assertEquals("/workspace/new.md", discovered.path)
            assertEquals(10L, discovered.latest.messageId)
            assertNull(tracker.get(source, computeArtifactSlug("/workspace/old.md")))
            assertNull(tracker.get(source, computeArtifactSlug("/workspace/gen1.md")))

            val targetPath = "/workspace/plan.md"
            val writeOut =
                JSONObject()
                    .put("resolved_path", targetPath)
                    .put("files_modified", JSONArray().put(targetPath))
                    .put("bytes_written", 6)
                    .toString()
            val callRow =
                JSONObject().put("id", 20L).put("role", "assistant").put(
                    "tool_calls",
                    JSONArray().put(
                        JSONObject().put("id", "c1").put("type", "function").put(
                            "function",
                            JSONObject()
                                .put("name", "write_file")
                                .put("arguments", JSONObject().put("path", targetPath).put("content", "report").toString()),
                        ),
                    ),
                )
            val resultRow =
                JSONObject()
                    .put("id", 21L)
                    .put("role", "tool")
                    .put("tool_call_id", "c1")
                    .put("tool_name", "write_file")
                    .put("content", writeOut)
            val olderGen1 = readHistoryRows(JSONArray().put(callRow)).verifiedTranscript("", key)
            val newerGen2 = readHistoryRows(JSONArray().put(resultRow)).verifiedTranscript(gen2, key)
            val crossMapped = mapHistory(olderGen1 + newerGen2)
            assertNull((crossMapped.single().parts.single() as Part.Tool).writeProof)
            val crossPaged = mapHistory(newerGen2).bindEarlierTools(olderGen1, 21L)
            assertNull((crossPaged.single().parts.single() as Part.Tool).writeProof)

            val olderGen2 = readHistoryRows(JSONArray().put(callRow)).verifiedTranscript(gen2, key)
            val otherHistory = readHistoryRows(JSONArray().put(callRow)).verifiedTranscript(gen2, profileSessionKey("rose", "s2"))
            val foreign = mapHistory(newerGen2).bindEarlierTools(otherHistory, 21L)
            assertNull((foreign.single().parts.single() as Part.Tool).writeProof)
            val sameOwnerPaged = mapHistory(newerGen2).bindEarlierTools(olderGen2, 21L)
            assertEquals(phoneTextDigest("report"), (sameOwnerPaged.single().parts.single() as Part.Tool).writeProof?.original)
            val cached =
                ChatMsg(
                    "assistant",
                    listOf(Part.Reasoning(0, "旧", 1L, done = true), sameOwnerPaged.single().parts.single(), Part.Text("更新完毕")),
                    serverId = 21L,
                )
            val verified = ChatMsg("assistant", listOf(Part.Text("更新完毕")), serverId = 21L).withArtifactSource(gen2, key)
            assertEquals(listOf(verified), mergeHistoryPages(listOf(verified), listOf(cached)).messages)
            val differentHistory = cached.copy(sourceOwner = gen2, sourceHistory = profileSessionKey("rose", "s2"))
            assertEquals(listOf(verified), mergeHistoryPages(listOf(verified), listOf(differentHistory)).messages)
        }
}
