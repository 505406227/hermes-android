package app.hermes.android

import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PrivateReplyFilesTest {
    private fun officeReplyRows(
        history: List<ChatMsg>,
        live: List<Part>? = null,
    ) = privateReplyRows(history, live, "rose", "one", local = true).mapValues { it.value.office }

    @get:Rule val temp = TemporaryFolder()
    private val id = "a".repeat(32)
    private val second = "b".repeat(32)
    private val fence = "```hermes-file\n$id\n```"
    private val tool =
        Part.Tool(
            "call",
            "phone_office",
            "completed",
            "",
            """{"id":"$id","format":"docx"}""",
            1,
            false,
        )

    @Test fun completeDuplicateMissingAndBrokenFencesProduceOneLookupPerId() {
        for (body in listOf(
            fence,
            "$fence\n\n$fence",
            "已完成",
            fence.dropLast(3),
            "hermes-file $id",
        )) {
            assertEquals(listOf(id), referencedOfficeFiles(listOf(tool, Part.Text(body), tool)))
        }
        assertEquals(listOf(id), referencedOfficeFiles(listOf(Part.Text("$fence\n\n$fence"))))
        assertEquals(
            listOf(id, second),
            referencedOfficeFiles(listOf(tool, Part.Text(fence.replace(id, second)))),
        )
        assertTrue(
            referencedOfficeFiles(
                listOf(Part.Text("hermes-file $id"), Part.Text(fence.dropLast(3))),
            ).isEmpty(),
        )
        for (invalid in listOf(
            tool.copy(failed = true),
            tool.copy(status = "started"),
            tool.copy(truncated = true),
            tool.copy(name = "terminal"),
            tool.copy(result = """{"id":"$id","error":"denied"}"""),
            tool.copy(result = """{"id":"../$id"}"""),
        )) {
            assertTrue(referencedOfficeFiles(listOf(invalid)).isEmpty())
        }
    }

    @Test fun flatToolHistoryAndTheFinalLiveOrSavedAnswerShareOneCard() {
        val rows =
            listOf(ChatMsg("user", listOf(Part.Text("文档"))), ChatMsg("assistant", listOf(tool)))
        val body = listOf(Part.Text("好了\n\n$fence\n\n$fence"))
        val expected = mapOf(2 to listOf(id))
        assertEquals(expected, officeReplyRows(rows, body))
        assertEquals(expected, officeReplyRows(rows + ChatMsg("assistant", body)))
        assertEquals(
            expected,
            officeReplyRows(rows + ChatMsg("assistant", listOf(Part.Text("好了")))),
        )
        assertEquals(mapOf(1 to listOf(id)), officeReplyRows(rows))
        assertTrue(officeReplyRows(listOf(ChatMsg("user", body))).isEmpty())
    }

    @Test fun localDocumentsRequireTheExactOwnerBotAndSessionAndRejectChangedContent() {
        val home = temp.newFolder()
        val dir = File(home, "hermes-home/.hermes/android-exports").also { it.mkdirs() }
        val data = byteArrayOf(80, 75, 3, 4)
        val file = File(dir, "$id.docx").apply { writeBytes(data) }
        val meta = File(dir, "$id.json")
        val source = JSONObject().put("title", "计划").put("format", "docx").put("bytes", data.size)
        meta.writeText(source.toString())
        val legacy = requireNotNull(officeFile(home, id))
        assertNull(legacy.origin)
        assertTrue(runBlocking { legacy.load() }.contentEquals(data))
        val owner = "1".repeat(64)
        val scope = JSONObject().put("account", owner).put("profile", "rose").put("session", "one")
        source.put("scope", scope)
        meta.writeText(source.toString())
        assertNull(officeFile(home, id))
        source.put("sha256", data.toByteString().sha256().hex())
        meta.writeText(source.toString())
        val scoped = requireNotNull(officeFile(home, id))
        val origin = requireNotNull(scoped.origin)
        assertTrue(origin.matches(owner, "rose", setOf("one")))
        assertFalse(origin.matches("2".repeat(64), "rose", setOf("one")))
        assertFalse(origin.matches(owner, "lily", setOf("one")))
        assertFalse(origin.matches(owner, "rose", setOf("two")))
        assertTrue(runBlocking { scoped.load() }.contentEquals(data))
        assertThrows(IllegalStateException::class.java) { runBlocking { legacy.load() } }
        file.writeBytes(byteArrayOf(80, 75, 4, 4))
        assertThrows(IllegalStateException::class.java) { runBlocking { scoped.load() } }
        file.writeBytes(data)
        scope.put("profile", "lily")
        meta.writeText(source.toString())
        assertThrows(IllegalStateException::class.java) { runBlocking { scoped.load() } }
        assertTrue(file.readBytes().contentEquals(data))
    }

    @Test fun deniedPrivateSessionAliasesAndGroupKeysCannotBackFileAccess() {
        fun permitted(session: String) =
            privateLibrarySourceAllowed(
                "rose",
                session,
                denied = { _, id -> id == "revoked" },
                aliases = { _, id ->
                    if (id ==
                        "alias"
                    ) {
                        setOf("revoked")
                    } else {
                        emptySet()
                    }
                },
            )
        assertTrue(permitted("one"))
        for (id in listOf(
            "alias",
            "revoked",
            "group:chat",
            "mo-bot/lily/one",
            "",
        )) {
            assertFalse(permitted(id))
        }
    }

    @Test fun recreatedSameNameBotAcceptsVerifiedHistoryAndRejectsUnstampedOrPriorCachedRows() =
        runBlocking {
            val device = DeliveryPersistenceTest.Device(temp.newFolder())
            val index = LibraryArtifactIndex(device, "account")
            val confirmed = ConfirmedDeliveries(index::sourceOwner)
            val history = profileSessionKey("rose", "one")
            val path = "/opt/data/reports/plan.md"
            val body = "report"
            val writeResult =
                JSONObject()
                    .put("resolved_path", path)
                    .put("files_modified", JSONArray().put(path))
                    .put("bytes_written", body.length)
                    .put("verified", true)
                    .toString()
            val receipt = Part.Tool("write-1", "write_file", "completed", "", writeResult, 1L, false, serverMessageId = 21L)
            val rawCall =
                JSONObject()
                    .put("id", 20L)
                    .put("role", "assistant")
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", receipt.callId)
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "write_file")
                                        .put("arguments", JSONObject().put("path", path).put("content", body).toString()),
                                ),
                        ),
                    )
            val rawResult =
                JSONObject()
                    .put("id", 21L)
                    .put("role", "tool")
                    .put("tool_call_id", receipt.callId)
                    .put("tool_name", "write_file")
                    .put("content", writeResult)
            val rawAnswer = JSONObject().put("id", 22L).put("role", "assistant").put("content", "已生成")

            assertEquals("", index.sourceOwner("rose"))
            val gen1 =
                index
                    .indexSessionMessages(
                        "rose",
                        "one",
                        "旧对话",
                        listOf(SessionMessage("assistant", "", serverId = 21L, orderedParts = listOf(receipt))),
                    ).single()
            assertEquals("", gen1.indexOwner)

            index.retainProfiles(setOf("lily"))
            index.verifiedProfiles(setOf("rose", "lily"))
            val u2 = requireNotNull(index.sourceOwner("rose"))
            assertTrue(u2.isNotEmpty())
            val echo = SessionMessage("assistant", "", serverId = 21L, orderedParts = listOf(receipt))
            assertTrue(index.indexSessionMessages("rose", "one", "旧缓存", listOf(echo)).isEmpty())
            val gen2 =
                index
                    .indexSessionMessages(
                        "rose",
                        "one",
                        "新对话",
                        listOf(echo.withSourceOwner(u2, history)),
                    ).single()
            assertEquals(u2, gen2.indexOwner)

            for (staleOwner in listOf<String?>(null, "")) {
                val staleFlat =
                    listOf(
                        ChatMsg("assistant", listOf(receipt.copy(sourceOwner = staleOwner)), serverId = 21L, sourceOwner = staleOwner),
                        ChatMsg("assistant", listOf(Part.Text("旧回复")), serverId = 22L, sourceOwner = staleOwner),
                    )
                val staleReply =
                    privateReplyRows(staleFlat, null, "rose", "one", local = false, confirmed = confirmed::get)
                        .getValue(1)
                        .generated
                        .single()
                assertEquals("", staleReply.indexOwner)
                assertNotEquals(u2, staleReply.indexOwner)
                assertFalse(gen2.sameDeliveryAs(staleReply))

                val staleTruncated =
                    listOf(
                        ChatMsg(
                            "assistant",
                            listOf(receipt.copy(result = "…", truncated = true, sourceOwner = staleOwner)),
                            serverId = 21L,
                            sourceOwner = staleOwner,
                        ),
                    )
                confirmed.resolve(
                    staleTruncated,
                    "rose",
                    "one",
                    "新对话",
                    {},
                    latest = { error("not streamed") },
                    expand = { error("unstamped or prior truncated row must not expand") },
                    add = { error("must not index") },
                )
                assertTrue(privateReplyRows(staleTruncated, null, "rose", "one", local = false, confirmed = confirmed::get).isEmpty())
            }

            val unverified =
                ChatMsg(
                    "assistant",
                    listOf(receipt.copy(serverMessageId = null), Part.Text("已生成")),
                    serverId = 22L,
                    nativeAdmissionId = "admitted",
                )
            confirmed.resolve(
                listOf(unverified),
                "rose",
                "one",
                "旧流",
                {},
                latest = { error("a cached call ID does not prove a new turn") },
                expand = { error("not truncated") },
                add = { error("unverified reply") },
            )
            val pendingStream = unverified.withArtifactSource(u2, history)
            var u3 = ""
            val serverTurnForSwap =
                listOf(
                    ChatMsg("user", listOf(Part.Text("写计划")), serverId = 19L),
                    ChatMsg("assistant", listOf(receipt), serverId = 21L),
                    unverified.copy(parts = listOf(Part.Text("已生成"))),
                ).map { it.withArtifactSource(u2, history) }
            confirmed.resolve(
                listOf(pendingStream),
                "rose",
                "one",
                "新对话",
                {},
                latest = {
                    index.retainProfiles(setOf("lily"))
                    index.verifiedProfiles(setOf("rose", "lily"))
                    u3 = requireNotNull(index.sourceOwner("rose"))
                    serverTurnForSwap
                },
                expand = { error("not truncated") },
                add = { error("must not commit across owner swap") },
                onVerifiedTools = { error("must not publish verified tools across owner swap") },
            )
            assertTrue(u3.isNotEmpty() && u3 != u2)
            assertTrue(privateReplyRows(listOf(pendingStream), null, "rose", "one", local = false, confirmed = confirmed::get).isEmpty())

            val stampedWire =
                readHistoryRows(JSONArray().put(rawCall).put(rawResult).put(rawAnswer))
                    .verifiedTranscript(u3, history)
            val mapped = mapHistory(stampedWire)
            val merged =
                mergeHistoryPages(
                    fetched = mapped,
                    local = listOf(ChatMsg("assistant", listOf(Part.Text("旧缓存")), serverId = 5L)),
                ).messages
            assertNull(merged.first { it.serverId == 5L }.sourceOwner)
            assertTrue(merged.filter { it.serverId != 5L }.all { it.sourceOwner == u3 })
            val pairedTool = merged.first { it.serverId == 21L }.parts.single() as Part.Tool
            assertEquals(u3, pairedTool.sourceOwner)
            assertEquals(phoneTextDigest(body), pairedTool.writeProof?.original)

            val gen3 =
                index
                    .indexSessionMessages(
                        "rose",
                        "one",
                        "三代对话",
                        listOf(echo.copy(orderedParts = listOf(pairedTool)).withSourceOwner(u3, history)),
                    ).single()
            assertEquals(u3, gen3.indexOwner)
            val verifiedReply =
                privateReplyRows(merged, null, "rose", "one", local = false, confirmed = confirmed::get)
                    .getValue(merged.lastIndex)
                    .generated
                    .single()
            assertEquals(u3, verifiedReply.indexOwner)
            assertEquals(index.sourceOwner("rose"), verifiedReply.indexOwner)
            assertTrue(gen3.sameDeliveryAs(verifiedReply))
            assertFalse(gen2.sameDeliveryAs(verifiedReply))

            val truncatedU3 =
                listOf(
                    ChatMsg(
                        "assistant",
                        listOf(Part.Text("报告"), pairedTool.copy(result = "…", truncated = true)),
                        serverId = 21L,
                        sourceOwner = u3,
                        sourceHistory = history,
                    ),
                )
            val verifiedTools = mutableListOf<Part.Tool>()
            confirmed.resolve(
                truncatedU3,
                "rose",
                "one",
                "三代对话",
                {},
                latest = { error("not streamed") },
                expand = {
                    ExpandedMessageResult.Loaded(
                        SessionMessage("tool", writeResult, toolName = "write_file", toolCallId = receipt.callId, serverId = 21L),
                    )
                },
                add = { index.recordDeliveries(it) },
                onVerifiedTools = { verifiedTools.addAll(it) },
            )
            assertEquals(u3, verifiedTools.single().sourceOwner)
            val expandedReply =
                privateReplyRows(truncatedU3, null, "rose", "one", local = false, confirmed = confirmed::get)
                    .getValue(0)
                    .generated
                    .single()
            assertEquals(u3, expandedReply.indexOwner)
            assertTrue(gen3.sameDeliveryAs(expandedReply))
            assertTrue(privateReplyRows(merged, null, "rose", "two", false).isEmpty())
            assertTrue(privateReplyRows(merged, null, "lily", "one", false).isEmpty())
            assertTrue(privateReplyRows(listOf(unverified), null, "rose", "one", false, { gen3 }).isEmpty())
            assertTrue(privateReplyRows(listOf(pendingStream), null, "rose", "one", false, { gen3 }).isEmpty())
            val current = unverified.withArtifactSource(u3, history)
            val currentCall = current.parts.filterIsInstance<Part.Tool>().single()
            val freshKey = requireNotNull(currentCall.deliveryLookup("rose", "one", current))
            assertNull(freshKey.confirmedResult(serverTurnForSwap))
            assertNull(currentCall.deliveryLookup("rose", "two", current))
            assertNull(currentCall.deliveryLookup("rose", profileSessionKey("lily", "one"), current))
            val mixed = listOf(merged.single { it.serverId == 21L }, pendingStream)
            assertEquals(setOf(0), privateReplyRows(mixed, null, "rose", "one", false).keys)
            val local = ChatMsg("assistant", listOf(Part.Text(fence)), serverId = 22L)
            assertTrue(privateReplyRows(listOf(local), null, "rose", "one", true, officeOwner = u3).isEmpty())
            val restored = privateReplyRows(listOf(local.withArtifactSource(u3, history)), null, "rose", "one", true, officeOwner = u3)
            assertEquals(listOf(id), restored.getValue(0).office)
        }
}
