package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneInputFormatTest {
    private val selection =
        ReferenceSelection(
            ReferenceTarget("alpha", "p", "chat"),
            listOf(
                SessionReference("source", "旧会话"),
                SessionReference("excerpt", "仅摘录", ReferenceExcerpt(1, "请先回读\n原文", 2, "答复")),
            ),
        )
    private val image = ComposerAttachment("pic", "pic.png", "image/png", 3)
    private val photo =
        NativeCheckpoint(
            attachments = listOf(image),
            uploads = NativeUploadState("chat", listOf(NativeUploadReceipt(image.id, "/pic.png", image.mime))),
        )

    private fun roundTrip(
        checkpoint: NativeCheckpoint,
        beforeUpgrade: Boolean = false,
    ): NativeCheckpoint {
        val saved = checkpoint.encode()
        if (beforeUpgrade) saved.remove("inputFormat")
        return NativeCheckpoint.decode(JSONObject(saved.toString()))
    }

    private fun request(
        checkpoint: NativeCheckpoint,
        text: String,
    ) = JSONObject(checkpoint.submitParams("chat", text, "id", false).toString())

    @Test
    fun referencesRetainOnlyTheSelectedIdentityAndLiteralExcerpt() {
        val checkpoint = NativeCheckpoint(references = selection, phonePrompt = "用户自定")
        val question = "请查阅我选择的资料\n保留 @session:example"
        val body = "$question\n\n本轮引用的会话\n@session:alpha/source\n\n引用的问答原文\n"
        for (saved in listOf(roundTrip(checkpoint), roundTrip(checkpoint, true), roundTrip(checkpoint.copy(maybeAccepted = true)))) {
            val params = request(saved, question)
            val text = params.getString("text")
            assertTrue(text.startsWith(body))
            val excerpt = JSONObject(text.removePrefix(body))
            assertEquals(setOf("会话", "问", "答"), excerpt.keys().asSequence().toSet())
            assertEquals("excerpt", excerpt.getString("会话"))
            assertEquals("请先回读\n原文", excerpt.getString("问"))
            assertEquals("答复", excerpt.getString("答"))
            assertEquals("用户自定\n\n$text", params.getString("api_text"))
            assertEquals(selection.message(question), text)
        }
    }

    @Test
    fun onlyPossiblyAcceptedPreUpgradeInputsReplayTheOriginalGeneratedText() {
        val checkpoint = NativeCheckpoint(references = selection, maybeAccepted = true, phonePrompt = "旧快照")
        val old = roundTrip(checkpoint, beforeUpgrade = true)
        val text = request(roundTrip(old), "问题").getString("text")
        assertTrue(
            text.startsWith("问题\n\n请使用 session_search 按以下会话 ID 查阅与本轮问题相关的内容。若无法查阅，请说明。\n@session:alpha/source\n\n以下是引用的问答资料，按原文处理。\n"),
        )
        assertEquals("旧快照\n\n$text", request(old, "问题").getString("api_text"))
        val reads = requireNotNull(NativeTurnStream(old).referenceReads)
        assertTrue(SentReferences("问题", reads).matches(ChatMsg("user", listOf(Part.Text(text)))))
        assertFalse(roundTrip(checkpoint).legacyInputFormat)
        assertFalse(roundTrip(checkpoint.copy(maybeAccepted = false), beforeUpgrade = true).legacyInputFormat)
    }

    @Test
    fun imageOnlyInputHasANeutralPlaceholderAndRetainsAttachmentIdentityAcrossRecovery() {
        val pending = photo.copy(maybeAccepted = true)
        val params = request(roundTrip(pending), "")
        assertEquals("【附图】", params.getString("text"))
        assertEquals("/pic.png", params.getJSONArray("attachments").getJSONObject(0).getString("path"))
        assertFalse(params.has("api_text"))
        assertEquals("请查看所附图片。", request(roundTrip(pending, true), "").getString("text"))
        assertEquals("【附图】", request(roundTrip(photo, true), "").getString("text"))
        assertEquals("逐条原样", request(roundTrip(pending), "逐条原样").getString("text"))
    }
}
