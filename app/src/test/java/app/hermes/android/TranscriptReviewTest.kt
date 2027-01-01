package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TranscriptReviewTest {
    private val original =
        ChatMsg(
            "user",
            listOf(Part.Text("review")),
            serverId = 4L,
            messageUid = "original",
            attachmentNames = listOf("photo.png"),
            attachmentIds = listOf("exact"),
        )
    private val row =
        TranscriptEntry(
            "row",
            "本人",
            true,
            "review",
            files = original.attachmentNames,
            row = ReadingRow("user", 4L, null, 12L),
        )
    private val chosen = ExcerptSelection("topic", listOf(TranscriptRound(listOf(row))))

    @Test
    fun onlyReviewedRowsAreExportableEvenForTheSameTextAndFileName() {
        val records = listOf(original)
        assertTrue(chosen.samePrivateSources(records, records + original.copy(serverId = 5L)))
        assertFalse(chosen.samePrivateSources(records, listOf(original.copy(messageUid = "changed"))))
        assertFalse(chosen.samePrivateSources(records, listOf(original.copy(attachmentIds = listOf("changed")))))
        assertFalse(chosen.samePrivateSources(records, records + original))
        assertFalse(chosen.samePrivateSources(records, emptyList()))
        val local = original.copy(serverId = null)
        val transient = row.copy(row = ReadingRow("user", null, null, 0L, local))
        val localChoice = ExcerptSelection(null, listOf(TranscriptRound(listOf(transient))))
        assertTrue(localChoice.samePrivateSources(listOf(local), listOf(local, local.copy())))
        assertFalse(localChoice.samePrivateSources(listOf(local), listOf(local.copy())))
    }

    @Test
    fun aGroupEditInvalidatesThePreviewButUnrelatedEventsDoNot() {
        val event = HostedGroupEvent(7L, "event", "member", "name", "review", true, "thread", emptyList())
        val entries = listOf(row.copy(row = null, groupEvent = event.id, sequence = event.seq))
        val selected = ExcerptSelection(null, listOf(TranscriptRound(entries)))
        val records = listOf(event)
        assertTrue(selected.sameGroupSources(records, records + event.copy(seq = 8L, id = "newer")))
        assertFalse(selected.sameGroupSources(records, listOf(event.copy(author = "another"))))
        assertFalse(selected.sameGroupSources(records, listOf(event.copy(seq = 9L))))
        val flow = TranscriptShareState()
        var allowed = true
        flow.review(selected) { allowed }
        assertTrue(flow.matches(selected))
        allowed = false
        assertFalse(flow.matches(selected))
        flow.back()
        allowed = true
        assertFalse(flow.matches(selected))
    }

    @Test
    fun aMidWriteWithdrawalStopsFurtherChunksAndNamesStayHiddenAcrossOutputs() {
        val hidden =
            transcriptExcerpt(
                chosen.title,
                chosen.rounds,
                hideNames = true,
                strings = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.ZH_CN)),
            )
        assertEquals("会话摘录", hidden.subject)
        assertFalse(hidden.markdown().contains("本人"))
        assertFalse(hidden.plainText().contains("topic"))
        assertTrue(hidden.markdown().contains("photo.png"))
        val text = "a".repeat(160 * 1024)
        val result = PreparedTranscript(hidden, TranscriptFormat.Markdown, text, emptyList(), emptyList())
        val bytes = ByteArrayOutputStream()
        assertTrue(runCatching { result.write(bytes) { bytes.size() == 0 } }.isFailure)
        assertEquals(64 * 1024, bytes.size())
        bytes.reset()
        result.write(bytes)
        assertEquals(text.length, bytes.size())
        result.close()
        assertFalse(result.readable())
        assertTrue(runCatching { result.write(bytes) }.isFailure)
    }

    @Test
    fun aReviewedExportStopsOnTheFirstPrivacyOrFormatChangeEvenBeforeTheNextFrame() {
        val flow = TranscriptShareState()
        var allowed = true
        flow.review(chosen) { allowed }
        val displayed = flow.outputFor(chosen)
        assertTrue(displayed())
        flow.hideNames = true
        assertFalse(displayed())
        val hidden = flow.outputFor(chosen)
        assertTrue(hidden())
        assertEquals(TranscriptFormat.Picture, flow.format)
        flow.format = TranscriptFormat.Markdown
        assertFalse(hidden())
        val image = flow.outputFor(chosen)
        assertTrue(image())
        allowed = false
        assertFalse(image())
        flow.back()
        allowed = true
        flow.review(chosen.copy()) { true }
        assertFalse(image())
    }

    @Test
    fun hiddenNamesAndAttachmentsUseTheReviewLanguageWithoutChangingUserContent() {
        val a = row.copy(key = "a", speaker = "Secret", speakerKey = "A", mine = false)
        val b = a.copy(key = "b", speakerKey = "B")
        val rounds = listOf(TranscriptRound(listOf(row, a, b)))
        val english =
            transcriptExcerpt(
                "private",
                rounds,
                hideNames = true,
                locale = HermesLocale.EN,
                strings = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.EN)),
            )
        assertEquals("Chat excerpt", english.subject)
        assertEquals("Chat excerpt.txt", english.fileName(TranscriptFormat.Text))
        assertEquals(listOf("Me", "Assistant 1", "Assistant 2"), english.messages.map { it.speaker })
        for (output in listOf(english.plainText(), english.markdown())) {
            assertTrue("Attachment · photo.png" in output)
            assertTrue("review" in output)
            assertFalse("Secret" in output || "private" in output || "本人" in output)
        }
        val arabic =
            transcriptExcerpt(
                "private",
                rounds,
                hideNames = true,
                locale = HermesLocale.AR,
                strings = TranscriptExcerptStrings.from(TestXmlResources.resourcesFor(HermesLocale.AR)),
            )
        assertTrue("المرفق · photo.png" in arabic.markdown())
        assertEquals("مقتطف من المحادثة", arabic.subject)
        assertFalse("Secret" in arabic.plainText())
    }

    @Test
    fun anonymousAttachmentsNeverDoubleLabelAcrossTranscriptsAndExports() {
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val msg =
            ChatMsg(
                "user",
                listOf(Part.Text("look")),
                serverId = 9L,
                attachmentNames = listOf("../bad/?", "report.pdf"),
            )
        val privateEntry =
            privateTranscript(
                timeline = listOf(SubagentTimelineMessage(msg, historyIndex = 0)),
                assistant = "Hermes",
                attachmentLabel = { zhRes.getString(R.string.parity_share_attachment, it) },
                untitledAttachment = { zhRes.getString(R.string.transcript_untitled_attachment, it) },
            ).single()
        assertEquals(setOf(0), privateEntry.anonymousFileIndices)
        assertTrue("附件 1" in privateEntry.text)
        assertFalse("附件 · 附件 1" in privateEntry.text)
        assertTrue("附件 · report.pdf" in privateEntry.text)

        val room =
            HostedGroupRoom(
                profile = "default",
                id = "r1",
                name = "Room",
                members = emptyList(),
                created = true,
                updatedAt = 0L,
            )
        val event =
            HostedGroupEvent(
                seq = 1L,
                id = "e1",
                memberId = "m1",
                author = "Alice",
                text = "look",
                mine = false,
                threadId = "",
                files =
                    listOf(
                        HostedGroupFile("f1", "///", "image/png", 10L, "image"),
                        HostedGroupFile("f2", "ok.png", "image/png", 10L, "image"),
                    ),
            )
        val groupEntry =
            groupTranscript(
                room = room,
                events = listOf(event),
                attachmentLabel = { zhRes.getString(R.string.parity_share_attachment, it) },
                untitledAttachment = { zhRes.getString(R.string.transcript_untitled_attachment, it) },
            ).single()
        assertEquals(setOf(0), groupEntry.anonymousFileIndices)
        assertTrue("附件 1" in groupEntry.text)
        assertFalse("附件 · 附件 1" in groupEntry.text)

        val crossLocaleExcerpt =
            transcriptExcerpt(
                title = null,
                rounds = listOf(TranscriptRound(listOf(privateEntry))),
                locale = HermesLocale.EN,
                strings = TranscriptExcerptStrings.from(enRes),
            )
        for (output in listOf(crossLocaleExcerpt.markdown(), crossLocaleExcerpt.plainText())) {
            assertTrue("Attachment 1" in output)
            assertFalse("Attachment · Attachment 1" in output)
            assertFalse("Attachment · 附件 1" in output)
            assertTrue("Attachment · report.pdf" in output)
        }
    }
}
