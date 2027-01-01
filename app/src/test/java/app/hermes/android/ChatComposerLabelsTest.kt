package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class ChatComposerLabelsTest {
    private val resDir: File by lazy {
        listOf(File("src/main/res"), File("app/src/main/res"))
            .firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from ${File(".").absolutePath}")
    }

    private fun loadStrings(file: File): Map<String, String> {
        if (!file.isFile) return emptyMap()
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return buildMap {
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                put(el.getAttribute("name"), unescapeXml(el.textContent.orEmpty()))
            }
        }
    }

    private fun unescapeXml(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                val nxt = value[i + 1]
                when (nxt) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '\'', '"', '@', '?', '\\' -> out.append(nxt)
                    else -> {
                        out.append('\\')
                        out.append(nxt)
                    }
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    private fun xmlDirFor(locale: HermesLocale): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> "values-b+zh+Hans"
            HermesLocale.EN -> "values-en"
            HermesLocale.AR -> "values-ar"
            HermesLocale.JA -> "values-ja"
            HermesLocale.KO -> "values-ko"
            HermesLocale.DE -> "values-de"
            HermesLocale.FR -> "values-fr"
            HermesLocale.ES -> "values-es"
            HermesLocale.PT_BR -> "values-pt-rBR"
        }

    private val baseStrings: Map<String, String> by lazy {
        loadStrings(File(resDir, "values/strings_parity.xml")) +
            loadStrings(File(resDir, "values/strings_composer.xml"))
    }

    private fun xmlStrings(locale: HermesLocale): Map<String, String> {
        val dir = xmlDirFor(locale)
        return baseStrings +
            loadStrings(File(resDir, "$dir/strings_parity.xml")) +
            loadStrings(File(resDir, "$dir/strings_composer.xml"))
    }

    private fun formatXml(
        locale: HermesLocale,
        key: String,
        vararg args: Any,
    ): String {
        val template = checkNotNull(xmlStrings(locale)[key]) { "Missing XML key $key for $locale" }
        if (args.isEmpty()) return template
        return String.format(locale.toJavaLocale() ?: Locale.ROOT, template, *args)
    }

    private fun resName(resId: Int): String =
        when (resId) {
            R.string.composer_action_mic -> "composer_action_mic"
            R.string.composer_action_mic_auto_send -> "composer_action_mic_auto_send"
            R.string.parity_action_stop -> "parity_action_stop"
            R.string.composer_action_clear -> "composer_action_clear"
            R.string.composer_action_queue -> "composer_action_queue"
            R.string.composer_action_interject -> "composer_action_interject"
            R.string.composer_action_image_choice -> "composer_action_image_choice"
            R.string.composer_action_send_suggestion -> "composer_action_send_suggestion"
            R.string.parity_chat_send -> "parity_chat_send"
            R.string.composer_review_approval -> "composer_review_approval"
            R.string.composer_review_question -> "composer_review_question"
            R.string.composer_attachment_close -> "composer_attachment_close"
            R.string.composer_attachment_add -> "composer_attachment_add"
            R.string.composer_read_only_plain -> "composer_read_only_plain"
            R.string.composer_read_only_channel -> "composer_read_only_channel"
            R.string.composer_retained_draft_and_unconfirmed -> "composer_retained_draft_and_unconfirmed"
            R.string.composer_retained_draft -> "composer_retained_draft"
            R.string.composer_block_text_updating -> "composer_block_text_updating"
            R.string.composer_block_standard_mode -> "composer_block_standard_mode"
            R.string.composer_block_draft_review -> "composer_block_draft_review"
            R.string.composer_block_queue_failed -> "composer_block_queue_failed"
            R.string.composer_block_check_task -> "composer_block_check_task"
            R.string.composer_block_images_only -> "composer_block_images_only"
            R.string.composer_block_answer_first -> "composer_block_answer_first"
            R.string.composer_block_cmd_attachments -> "composer_block_cmd_attachments"
            R.string.composer_block_attachment_required -> "composer_block_attachment_required"
            R.string.composer_block_cmd_unavailable -> "composer_block_cmd_unavailable"
            R.string.composer_block_tasks_pending -> "composer_block_tasks_pending"
            R.string.composer_block_check_prev_cmd -> "composer_block_check_prev_cmd"
            R.string.composer_block_task_or_draft_changed -> "composer_block_task_or_draft_changed"
            else -> error("Unexpected resource id: $resId")
        }

    @Test
    fun branchHelpersSelectExpectedResourceIds() {
        assertEquals(R.string.composer_attachment_add, composerAttachmentDescriptionRes(false))
        assertEquals(R.string.composer_attachment_close, composerAttachmentDescriptionRes(true))
        assertEquals(R.string.composer_review_approval, composerReviewDescriptionRes(true))
        assertEquals(R.string.composer_review_question, composerReviewDescriptionRes(false))
        assertEquals(R.string.composer_read_only_plain, composerReadOnlyChannelRes("  "))
        assertEquals(R.string.composer_read_only_channel, composerReadOnlyChannelRes("Discord"))
        assertEquals(R.string.composer_retained_draft, composerRetainedDraftRes(false))
        assertEquals(R.string.composer_retained_draft_and_unconfirmed, composerRetainedDraftRes(true))
        assertEquals(R.string.composer_action_mic, ComposerAction.Mic.labelRes())
        assertEquals(R.string.composer_action_mic_auto_send, ComposerAction.Mic.labelRes(sendVoice = true))
        assertEquals(R.string.parity_chat_send, ComposerAction.Send.labelRes())
        assertEquals(R.string.composer_action_send_suggestion, ComposerAction.Send.labelRes(sendSuggestion = true))
        assertEquals(R.string.composer_action_interject, ComposerAction.Interject.labelRes())
    }

    @Test
    fun leadingButtonAndActionCopyResolveFromXmlAcrossLocales() {
        assertEquals("Add attachment", formatXml(HermesLocale.EN, resName(composerAttachmentDescriptionRes(false))))
        assertEquals("Close attachment panel", formatXml(HermesLocale.EN, resName(composerAttachmentDescriptionRes(true))))
        assertEquals("Hide keyboard and review approval", formatXml(HermesLocale.EN, resName(composerReviewDescriptionRes(true))))
        assertEquals("Hide keyboard and view question", formatXml(HermesLocale.EN, resName(composerReviewDescriptionRes(false))))
        assertEquals("Hide keyboard and view queue (12)", formatXml(HermesLocale.EN, "composer_queue_cd", "12"))
        assertEquals("收起键盘，查看 12 条待发", formatXml(HermesLocale.ZH_CN, "composer_queue_cd", "12"))
        assertEquals("إضافة مرفق", formatXml(HermesLocale.AR, resName(composerAttachmentDescriptionRes(false))))
        assertTrue(
            formatXml(HermesLocale.AR, "composer_queue_cd", HermesLocale.AR.isolateTitle("12"))
                .contains("\u206812\u2069"),
        )
        assertEquals("插话", formatXml(HermesLocale.ZH_CN, resName(ComposerAction.Interject.labelRes())))
        for (action in ComposerAction.entries) {
            for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
                val label = formatXml(locale, resName(action.labelRes()))
                assertTrue(label.isNotBlank())
                assertFalse(label.any { it in '\u4e00'..'\u9fff' })
            }
        }
    }

    @Test
    fun suggestionNoticesQueueImpactAndExtraLocalesStayIntact() {
        val text = "Ops Bot · 42"
        assertEquals("Insert", formatXml(HermesLocale.EN, "composer_suggestion_fill"))
        assertEquals("إدراج", formatXml(HermesLocale.AR, "composer_suggestion_fill"))
        assertEquals("填入", formatXml(HermesLocale.ZH_CN, "composer_suggestion_fill"))
        assertTrue(formatXml(HermesLocale.EN, "composer_suggestion_cd", text).endsWith(text))
        assertTrue(
            formatXml(HermesLocale.AR, "composer_suggestion_cd", HermesLocale.AR.isolateTitle(text))
                .endsWith("\u2068$text\u2069"),
        )
        for (reason in ComposerBlock.entries) {
            val key = resName(reason.messageRes)
            assertTrue(formatXml(HermesLocale.ZH_CN, key).any { it in '\u4e00'..'\u9fff' })
            assertTrue(formatXml(HermesLocale.EN, key).any { it in 'a'..'z' })
            assertTrue(formatXml(HermesLocale.AR, key).any { it in '\u0600'..'\u06ff' })
        }
        assertEquals(
            "将移除当前会话的 1 条待发消息，保留输入框中的草稿。",
            formatXml(
                HermesLocale.ZH_CN,
                "composer_clear_paused_impact",
                "1",
                formatXml(HermesLocale.ZH_CN, resName(composerRetainedDraftRes(false))),
            ),
        )
        assertEquals(
            "将移除当前会话的 2 条待发消息，保留草稿和未确认消息。",
            formatXml(
                HermesLocale.ZH_CN,
                "composer_clear_paused_impact",
                "2",
                formatXml(HermesLocale.ZH_CN, resName(composerRetainedDraftRes(true))),
            ),
        )
        assertTrue(formatXml(HermesLocale.EN, "composer_clear_waiting_impact", "5").contains("server queue"))
        assertTrue(
            formatXml(HermesLocale.AR, "composer_clear_waiting_impact", HermesLocale.AR.isolateTitle("12"))
                .contains("\u206812\u2069"),
        )
        assertEquals("本机归档记录 · 仅查看", formatXml(HermesLocale.ZH_CN, "composer_local_archive_chat"))
        assertEquals("本机归档 · 仅查看", formatXml(HermesLocale.ZH_CN, "composer_local_archive"))
        assertEquals(
            "\u2068/review\u2069 · \u2068Status 42\u2069",
            formatXml(
                HermesLocale.AR,
                "composer_command_cd",
                HermesLocale.AR.isolateTitle("/review"),
                HermesLocale.AR.isolateTitle("Status 42"),
            ),
        )
        val extras =
            listOf(
                HermesLocale.JA,
                HermesLocale.KO,
                HermesLocale.DE,
                HermesLocale.FR,
                HermesLocale.ES,
                HermesLocale.PT_BR,
            )
        for (locale in extras) {
            assertNotEquals(formatXml(locale, "parity_chat_send"), "Send")
            assertNotEquals(formatXml(locale, "composer_action_mic"), formatXml(HermesLocale.EN, "composer_action_mic"))
            assertNotEquals(
                formatXml(locale, "composer_action_mic_auto_send"),
                formatXml(HermesLocale.EN, "composer_action_mic_auto_send"),
            )
            assertNotEquals(
                formatXml(locale, "composer_release_to_cancel"),
                formatXml(HermesLocale.EN, "composer_release_to_cancel"),
            )
            assertNotEquals(formatXml(locale, "composer_transcribe"), formatXml(HermesLocale.EN, "composer_transcribe"))
            assertNotEquals(formatXml(locale, "composer_retry"), formatXml(HermesLocale.EN, "composer_retry"))
            assertNotEquals(formatXml(locale, "composer_discard"), formatXml(HermesLocale.EN, "composer_discard"))
            assertNotEquals(
                formatXml(locale, "composer_transcript_not_saved"),
                formatXml(HermesLocale.EN, "composer_transcript_not_saved"),
            )
            assertNotEquals(
                formatXml(locale, "composer_live_transcript"),
                formatXml(HermesLocale.EN, "composer_live_transcript"),
            )
            assertNotEquals(
                formatXml(locale, "composer_transcribing"),
                formatXml(HermesLocale.EN, "composer_transcribing"),
            )
            assertNotEquals(
                formatXml(locale, "composer_insert_question"),
                formatXml(HermesLocale.EN, "composer_insert_question"),
            )
            assertNotEquals(
                formatXml(locale, "composer_confirm_clear"),
                formatXml(HermesLocale.EN, "composer_confirm_clear"),
            )
            assertNotEquals(
                formatXml(locale, "composer_clear_paused_queue"),
                formatXml(HermesLocale.EN, "composer_clear_paused_queue"),
            )
            assertNotEquals(
                formatXml(locale, "composer_clear_waiting_impact", "3"),
                formatXml(HermesLocale.EN, "composer_clear_waiting_impact", "3"),
            )
            assertNotEquals(
                formatXml(locale, "composer_clear_paused_impact", "2", formatXml(locale, "composer_retained_draft_and_unconfirmed")),
                formatXml(locale, "composer_clear_paused_impact", "2", formatXml(locale, "composer_retained_draft")),
            )
        }
        for (locale in HermesLocale.entries) {
            assertNotEquals(
                formatXml(locale, "composer_live_transcript"),
                formatXml(locale, "composer_transcribing"),
            )
        }
    }
}
