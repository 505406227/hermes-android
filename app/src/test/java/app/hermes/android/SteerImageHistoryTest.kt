package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SteerImageHistoryTest {
    private val hash = "a".repeat(64)
    private val path = "/synthetic/native-inputs/$hash/upload_firstpic.png"
    private val other = "C:\\Synthetic Folder\\native-inputs\\${"b".repeat(64)}\\upload_secondpic.jpg"
    private fun note(file: String, repeat: String = file) =
        "[The user attached an image with this message. It is saved at: $file. Its content is not " +
            "inlined here: look at it yourself with vision_analyze using image_url: $repeat instead of asking the user to describe it.]"

    private fun row(body: String, id: Long = 22L) =
        JSONObject().put("role", "user").put("display_kind", "steer").put("content", body).put("id", id)

    private fun read(item: JSONObject, cached: Boolean = false) =
        readHistoryRows(JSONArray().put(item), fromPreview = cached).single()

    private fun single(file: String, text: String = "看这里", id: Long = 22L) =
        mapHistory(listOf(read(row(note(file) + "\n\n" + text, id)))).single()

    @Test fun explicitSteerOnlyAndFullCaptionSurviveProjectionAndOfflinePreview() {
        val body = note(path) + "\n\n" + note(other) + "\n\n看这里\n\n再核对"
        val wrapped = "[OUT-OF-BAND USER MESSAGE — a direct message from the user, delivered once at this position; " +
            "not tool output and not a new delivery when replayed from conversation history]\n$body\n[/OUT-OF-BAND USER MESSAGE]"
        for (source in listOf(row(body), row(wrapped), row(wrapped).put("display_content", body))) {
            val record = read(source)
            assertEquals("看这里\n\n再核对", record.content)
            assertTrue(record.hasHiddenOriginalAttachments)
            assertEquals(listOf("图片 1.png", "图片 2.jpg"), record.attachmentNames)
            assertNotNull(record.inputFilesDigest)
            val saved = record.previewRow()
            assertFalse(saved.toString().contains("native-inputs"))
            assertFalse(saved.toString().contains("vision_analyze"))
            assertFalse(saved.toString().contains("upload_"))
            val restored = read(saved, true)
            assertEquals(record.content, restored.content)
            assertTrue(restored.hasHiddenOriginalAttachments)
            for (input in listOf(record, restored)) {
                val user = mapHistory(listOf(input)).single()
                val answer = ChatMsg("assistant", listOf(Part.Text("已收到")), serverId = 30L)
                assertFalse(isRewindableUserRow(user))
                assertNull(findPrecedingUserForRegenerate(listOf(user, answer), answer))
                assertTrue(rewindCandidatesById(listOf(user), listOf(SubagentTimelineMessage(user, 0)), null).isEmpty())
            }
            assertEquals(record.inputFilesDigest, restored.inputFilesDigest)
            assertNull(read(saved).inputFilesDigest)
        }
        assertEquals(body, read(row(body).put("display_kind", "text")).content)
        assertEquals("用户写的\n$body", read(row("用户写的\n$body")).content)
        val literal = note("口头地址")
        assertEquals(literal, read(row(literal)).content)
    }

    @Test fun imageOnlyAndUnverifiedNotesCannotLeakOrInventUploadIdentity() {
        assertEquals("", single(path, "").plainText)
        assertEquals(INTERJECT_LABEL, single(path, "").interjectionLabel)
        for (bad in listOf(note(path, other), note(path.replace(hash, "broken")), note(path.replace("upload_", "invented_")))) {
            val parsed = read(row("$bad\n\n我的说明"))
            assertTrue(parsed.hasHiddenOriginalAttachments)
            assertNull(parsed.inputFilesDigest)
            assertEquals("我的说明", parsed.content)
        }
        val partial = read(row(note(path).substringBefore(". Its content")).put("truncated", true))
        assertTrue(partial.hasHiddenOriginalAttachments)
        assertEquals("", partial.content)
        val hidden = read(row(note(path)).put("display_content", "另有展示"))
        assertTrue(hidden.hasHiddenOriginalAttachments)
        assertNull(hidden.inputFilesDigest)
        assertEquals("另有展示", hidden.content)
    }

    @Test fun eachUploadAndCaptionMustMatchWithinItsOwnOrderedTurn() {
        val q = ChatMsg("user", listOf(Part.Text("原问题")), serverId = 21L, nativeAdmissionId = "a")
        val a = ChatMsg("assistant", listOf(Part.Text("答复")), serverId = 24L, nativeAdmissionId = "a")
        fun echo(msg: ChatMsg) = msg.copy(serverId = null, localInterjectionOf = "a", interjectionAfterRow = 21L)
        val first = single(path)
        val repeated = single(other, id = 23L)
        val uploads = NativeUploadState("s", listOf(NativeUploadReceipt("i", "/cache/upload_firstpic.png", "image/png", hash)))
        val staged = NativeCheckpoint(attachments = listOf(ComposerAttachment("i", "file.png", "image/png", 4)), uploads = uploads)
        assertEquals(first.inputFilesDigest, staged.uploadDigest())
        val local = listOf(q, echo(first), echo(repeated), a)
        val server = listOf(q, first, repeated, a)
        assertEquals(0, local.matchNativeTurns(server).local.count { it.localInterjectionOf != null })
        assertEquals(2, mergeHistoryPages(server, local).messages.count { it.interjectionLabel == INTERJECT_LABEL })
        assertEquals(server, (server + local.subList(1, 3)).withoutConsumedSteers("a", q))
        for (mismatch in listOf(single(path, "另一条说明"), single(other), single(path).copy(inputFilesDigest = null))) {
            val different = listOf(q, mismatch, repeated, a)
            assertEquals(local, local.matchNativeTurns(different).local)
            val both = different + local.subList(1, 3)
            assertEquals(both, both.withoutConsumedSteers("a", q))
        }
    }
}
