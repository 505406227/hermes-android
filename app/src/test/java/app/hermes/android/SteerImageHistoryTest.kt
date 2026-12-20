package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteerImageHistoryTest {
    private val hash = "a".repeat(64)
    private val path = "/synthetic/native-inputs/$hash/upload_firstpic.png"
    private val other = "C:\\Synthetic Folder\\native-inputs\\${"b".repeat(
        64,
    )}\\upload_secondpic.jpg"

    private fun note(
        file: String,
        repeat: String = file,
    ) = "[The user attached an image with this message. It is saved at: $file. " +
        "Its content is not inlined here: look at it yourself with vision_analyze " +
        "using image_url: $repeat instead of asking the user to describe it.]"

    private fun wrappedMessage(body: String) =
        "[OUT-OF-BAND USER MESSAGE — a direct message from the user, delivered once " +
            "at this position; not tool output and not a new delivery when replayed " +
            "from conversation history]\n$body\n[/OUT-OF-BAND USER MESSAGE]"

    private fun row(
        body: String,
        id: Long = 22L,
    ) = JSONObject()
        .put(
            "role",
            "user",
        ).put("display_kind", "steer")
        .put("content", body)
        .put("id", id)

    private fun read(
        item: JSONObject,
        cached: Boolean = false,
    ) = readHistoryRows(JSONArray().put(item), fromPreview = cached).single()

    private fun single(
        file: String,
        text: String = "看这里",
        id: Long = 22L,
    ) = mapHistory(listOf(read(row(note(file) + "\n\n" + text, id)))).single()

    @Test fun explicitSteerOnlyAndFullCaptionSurviveProjectionAndOfflinePreview() {
        val body = note(path) + "\n\n" + note(other) + "\n\n看这里\n\n再核对"
        val wrapped = wrappedMessage(body)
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
                assertTrue(
                    rewindCandidatesById(
                        listOf(user),
                        listOf(SubagentTimelineMessage(user, 0)),
                        null,
                    ).isEmpty(),
                )
            }
            assertEquals(record.inputFilesDigest, restored.inputFilesDigest)
            assertNull(read(saved).inputFilesDigest)
        }
        assertEquals(body, read(row(body).put("display_kind", "text")).content)
        assertEquals("用户写的\n看这里\n\n再核对", read(row("用户写的\n$body")).content)
        val literal = note("口头地址")
        assertEquals(literal, read(row(literal)).content)
    }

    @Test fun imageOnlyAndUnverifiedNotesCannotLeakOrInventUploadIdentity() {
        assertEquals("", single(path, "").plainText)
        assertEquals(INTERJECT_LABEL, single(path, "").interjectionLabel)
        for (bad in listOf(
            note(path, other),
            note(path.replace(hash, "broken")),
            note(path.replace("upload_", "invented_")),
        )) {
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
        val a =
            ChatMsg("assistant", listOf(Part.Text("答复")), serverId = 24L, nativeAdmissionId = "a")

        fun echo(msg: ChatMsg) = msg.copy(serverId = null, localInterjectionOf = "a", interjectionAfterRow = 21L)
        val first = single(path)
        val repeated = single(other, id = 23L)
        val uploads =
            NativeUploadState(
                "s",
                listOf(NativeUploadReceipt("i", "/cache/upload_firstpic.png", "image/png", hash)),
            )
        val staged =
            NativeCheckpoint(
                attachments = listOf(ComposerAttachment("i", "file.png", "image/png", 4)),
                uploads = uploads,
            )
        assertEquals(first.inputFilesDigest, staged.uploadDigest())
        val local = listOf(q, echo(first), echo(repeated), a)
        val server = listOf(q, first, repeated, a)
        assertEquals(
            0,
            local.matchNativeTurns(server).local.count {
                it.localInterjectionOf != null
            },
        )
        assertEquals(
            2,
            mergeHistoryPages(server, local).messages.count {
                it.interjectionLabel ==
                    INTERJECT_LABEL
            },
        )
        assertEquals(server, (server + local.subList(1, 3)).withoutConsumedSteers("a", q))
        for (mismatch in listOf(
            single(path, "另一条说明"),
            single(other),
            single(path).copy(inputFilesDigest = null),
        )) {
            val different = listOf(q, mismatch, repeated, a)
            assertEquals(local, local.matchNativeTurns(different).local)
            val both = different + local.subList(1, 3)
            assertEquals(both, both.withoutConsumedSteers("a", q))
        }
    }

    private val question =
        ChatMsg("user", listOf(Part.Text("原问题")), serverId = 21L, nativeAdmissionId = "a")
    private val answer =
        ChatMsg("assistant", listOf(Part.Text("已收到")), serverId = 39L, nativeAdmissionId = "a")

    private fun echo(msg: ChatMsg) = msg.copy(serverId = null, localInterjectionOf = "a", interjectionAfterRow = 21L)

    private fun plain(text: String) = echo(ChatMsg("user", listOf(Part.Text(text), Part.Note(INTERJECT_LABEL))))

    private fun assertBatch(
        records: List<SessionMessage>,
        echoes: List<ChatMsg>,
        matches: Boolean = true,
    ) {
        val physical = mapHistory(records)
        val local = listOf(question) + echoes + answer
        val server = listOf(question) + physical + answer
        val combined = server + echoes
        assertEquals(
            if (matches) emptyList() else echoes,
            local.matchNativeTurns(server).local.filter {
                it.localInterjectionOf !=
                    null
            },
        )
        assertEquals(
            if (matches) server else combined,
            combined.withoutConsumedSteers("a", question),
        )
        if (matches) {
            val history = mergeHistoryPages(server, local).messages
            assertEquals(records.size, history.count { it.interjectionLabel == INTERJECT_LABEL })
            assertTrue(history.none { it.localInterjectionOf != null })
        }
    }

    @Test fun mixedBatchesPreserveCaptionsAndUploadOrderAcrossRefreshPreviewAndRewindChecks() {
        val body = "先说一段\n保留分行\n${note(path)}\n\n说明\n${note(other)}\n\n说明\n最后的文字"
        val before = plain("先说一段\n保留分行")
        val after = plain("最后的文字")
        val a = echo(single(path, "说明"))
        val b = echo(single(other, "说明"))
        val combined = listOf(before, a, b, after)
        val expected = "先说一段\n保留分行\n说明\n说明\n最后的文字"
        val wrapped = wrappedMessage(body)
        for (source in listOf(row(body), row(wrapped), row(wrapped).put("display_content", body))) {
            val original = read(source)
            assertEquals(listOf("图片 1.png", "图片 2.jpg"), original.attachmentNames)
            val cache = original.previewRow()
            for (secret in listOf("upload_", "native-inputs", "vision_analyze")) {
                assertFalse(cache.toString().contains(secret))
                assertFalse(original.structuredSearchText.orEmpty().contains(secret))
            }
            for (item in listOf(original, read(cache, true))) {
                assertEquals(expected, item.content)
                assertTrue(item.hasHiddenOriginalAttachments)
                assertNotNull(item.inputFilesDigest)
                val displayed = mapHistory(listOf(item)).single()
                assertFalse(isRewindableUserRow(displayed))
                assertNull(findPrecedingUserForRegenerate(listOf(displayed, answer), answer))
                assertBatch(listOf(item), combined)
                assertBatch(listOf(item), listOf(before, b, a, after), false)
                assertBatch(listOf(item), listOf(before, a, a, after), false)
                assertBatch(
                    listOf(item),
                    listOf(before, a, b.copy(interjectionAfterRow = 22L), after),
                    false,
                )
                assertBatch(listOf(item), combined.dropLast(1), false)
                assertBatch(listOf(item), combined + after, false)
            }
        }
    }

    @Test fun imageOnlyAndMultiImageGroupsAreDistinctFromMultipleSteersAndPlainText() {
        val one = echo(single(path, ""))
        val two = echo(single(other, ""))
        val images = read(row("${note(path)}\n${note(other)}"))
        assertEquals("", images.content)
        assertBatch(listOf(images), listOf(one, two))
        val together = read(row("${note(path)}\n\n${note(other)}"))
        val album = echo(mapHistory(listOf(together)).single())
        assertBatch(listOf(images), listOf(album), false)
        assertBatch(listOf(together), listOf(one, two), false)
        val current = read(row("开头\n${note(path)}\n结尾"))
        assertEquals("开头\n结尾", current.content)
        assertBatch(listOf(current), listOf(plain("开头"), one, plain("结尾")))
        assertBatch(listOf(current), listOf(plain("开头"), echo(single(path, "结尾"))), false)
        assertBatch(listOf(current), listOf(plain("开头\n结尾")), false)
        val next = read(row("${note(path)}\n\n${note(other)}\n\n后续\n下一条", 24L))
        val annotated =
            echo(mapHistory(listOf(read(row("${note(path)}\n\n${note(other)}\n\n后续")))).single())
        assertBatch(listOf(images, next), listOf(one, two, annotated, plain("下一条")))
        assertBatch(listOf(read(row("相同\n相同"))), listOf(plain("相同"), plain("相同")))
    }

    @Test fun ordinaryLookalikesSurviveButPartialOrDamagedMergedRowsNeverClaimAnUpload() {
        for (literal in listOf(
            "原话 ${note(path)}",
            "> ${note(path)}",
            "保留\n${note("用户地址")}",
            "前缀\n[The user attached an image]",
        )) {
            assertEquals(literal, read(row(literal)).content)
            assertFalse(read(row(literal)).hasHiddenOriginalAttachments)
        }
        val body = "正文\n${note(path)}\n\n说明\n${note(other, path)}\n\n尾句"
        assertEquals(body, read(row(body).put("display_kind", "text")).content)
        assertEquals("正文\n说明\n尾句", read(row(body)).content)
        val cut = "正文\n${note(path)}\n\n说明\n${note(other).substringBefore(". Its content")}"
        val partial = read(row(cut).put("truncated", true))
        assertEquals("正文\n说明", partial.content)
        for (item in listOf(
            partial,
            read(row(body)),
            read(row(body).put("display_content", "正文")),
        )) {
            assertTrue(item.hasHiddenOriginalAttachments)
            assertNull(item.inputFilesDigest)
            assertFalse(item.previewRow().toString().contains("native-inputs"))
            assertFalse(isRewindableUserRow(mapHistory(listOf(item)).single()))
        }
    }
}
