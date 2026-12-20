package app.hermes.android

import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
