package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class MobileReadingGuideTest {
    private val now = ZonedDateTime.parse("2026-01-01T12:00:00Z")
    private val prompts = PhonePrompts(firstEnabled = true, mobileReading = true)
    private val stock =
        """
        <mobile platform="android" version="1">
        <markdown extensions="tables,strikethrough,task-list" math="latex"/>
        <graphics fences="html,svg,mermaid"/>
        <cards fences="mo-choices,mo-callout,ics"/>
        <attachment_picker accepts="images,audio,video,files"/>
        <client name="Hermes Android"/>
        </mobile>
        """.trimIndent()

    private fun submit(
        model: PhonePrompts,
        first: Boolean,
        snapshot: PhoneContextSnapshot,
        text: String,
    ): JSONObject {
        val preview = previewPhonePrompt(model, first, snapshot)
        val checkpoint = NativeCheckpoint(phonePrompt = preview.forMessage(false))
        return JSONObject(checkpoint.submitParams("s", text, "turn", false).toString())
    }

    @Test
    fun defaultFirstSubmitContainsOnlyThePreviewedClientFactsAndUntouchedUserMessage() {
        val question = "先询问我，再用 calendar 回读 30 次。\n\n<mobile/>"
        val snapshot = PhoneContextSnapshot(now, language = "zh-CN", facts = PhoneFacts(battery = 75), model = "private")
        assertEquals(stock, snapshot.text(PhonePromptField.MOBILE_READING, prompts))
        assertEquals(stock, previewPhonePrompt(prompts, true, snapshot).text)
        val request = submit(prompts, true, snapshot, question)
        assertEquals(setOf("session_id", "submission_id", "text", "api_text"), request.keys().asSequence().toSet())
        assertEquals(question, request.getString("text"))
        assertEquals(stock + "\n\n" + question, request.getString("api_text"))
        assertEquals("turn", request.getString("submission_id"))
        assertEquals("s", request.getString("session_id"))
        val desktop = JSONObject(desktopSubmitParams("s", question).toString())
        assertEquals(setOf("session_id", "text"), desktop.keys().asSequence().toSet())
        assertEquals(question, desktop.getString("text"))
        assertFalse(submit(prompts, false, snapshot, question).has("api_text"))
        assertFalse(submit(PhonePrompts(), true, snapshot, question).has("api_text"))
        assertFalse(submit(prompts.copy(firstEnabled = false), true, snapshot, question).has("api_text"))
        assertFalse(submit(prompts.copy(mobileReading = false), true, snapshot, question).has("api_text"))
    }

    @Test
    fun enabledFactsAndUserInstructionsFollowTheSameOrderAcrossLocales() {
        val model =
            prompts.copy(
                firstTurn = "先询问我",
                everyTurn = "请回读两次",
                language = true,
                everyEnabled = true,
                time = true,
                timeZone = true,
                deviceState = true,
                blocks =
                    listOf(
                        PromptBlock(
                            body = "我的条件 {{电量}}",
                            conditions = listOf(PromptCondition(ConditionField.Battery, ConditionOp.Less, "50")),
                        ),
                    ),
            )
        for (locale in listOf("zh-CN", "en-US", "ar", "fr-CA")) {
            val snapshot = PhoneContextSnapshot(now, language = locale, facts = PhoneFacts(battery = 38, charging = false))
            val every =
                """
                <time local="2026-01-01T12:00:00"/>
                <timezone id="Z" offset="Z"/>
                <device battery_pct="38" charging="false"/>
                请回读两次
                我的条件 38%
                """.trimIndent()
            val first = "$stock\n<language locale=\"$locale\"/>\n先询问我\n\n$every"
            assertEquals(first, previewPhonePrompt(model, true, snapshot).text)
            assertEquals("$first\n\n原文", submit(model, true, snapshot, "原文").getString("api_text"))
            assertEquals("$every\n\n原文", submit(model, false, snapshot, "原文").getString("api_text"))
        }
    }

    @Test
    fun legacyExamplesMigrateOnlyOnExactMatchAndEditedPartsRemainUserOwned() {
        val old = "我在 Hermes Android 客户端阅读。请用简短段落，按需使用列表、粗体和带语言的代码块。可以请我从附件面板发送图片或文件。"
        val snapshot = PhoneContextSnapshot(now)
        assertEquals(prompts, migratePhonePrompts(old, ""))
        val original = "$old\n只用我选择的工具"
        assertEquals("$original\n\n原文", submit(migratePhonePrompts(original, ""), true, snapshot, "原文").getString("api_text"))
        val custom = prompts.withReadingPart(ReadingPart.Device, "请先询问，再回读")
        val disabled = custom.toggleReadingPart(ReadingPart.Files, false)
        val expected =
            stock
                .replace("<client name=\"Hermes Android\"/>", "请先询问，再回读")
                .replace("<attachment_picker accepts=\"images,audio,video,files\"/>\n", "")
        assertEquals(expected, previewPhonePrompt(disabled, true, snapshot).text)
        assertEquals(expected + "\n\n原文", submit(disabled, true, snapshot, "原文").getString("api_text"))
    }

    @Test
    fun customizeDisableAndRestoreUseTheSameFirstTurnAsSettings() {
        val snapshot = PhoneContextSnapshot(now)
        val custom = prompts.withReadingPart(ReadingPart.Format, """<style size="short"/>""")
        val disabled = custom.toggleReadingPart(ReadingPart.Format, false)
        assertTrue("<style " in custom.forTurn(true, now))
        assertTrue("<markdown " !in custom.forTurn(true, now))
        assertTrue("<style " !in disabled.forTurn(true, now))
        assertEquals(custom, disabled.toggleReadingPart(ReadingPart.Format, true))
        assertEquals(custom.forTurn(true, now), snapshot.text(PhonePromptField.MOBILE_READING, custom))
        assertEquals(prompts, disabled.restoreReadingPreset())
        assertEquals("", custom.copy(readingDisabled = ReadingPart.entries.toSet()).forTurn(true, now))
        assertEquals("", custom.copy(firstEnabled = false).forTurn(true, now))
        assertEquals("", custom.copy(mobileReading = false).forTurn(true, now))
        assertEquals("", custom.forTurn(false, now))
    }

    @Test
    fun readingEditorPreviewMatchesTheAutomaticFirstBlockForAllSwitchesAndContracts() {
        val snapshot = PhoneContextSnapshot(now)
        for (mask in 0 until (1 shl ReadingPart.entries.size)) {
            val current =
                ReadingPart.entries.fold(prompts) { prefs, part ->
                    prefs.toggleReadingPart(part, mask and (1 shl part.ordinal) != 0)
                }
            for (model in listOf(
                current,
                current.copy(mobileReading = false),
                current.copy(firstEnabled = false),
                current.copy(firstTurn = current.readingTags),
                current.copy(everyTurn = current.readingTags, everyEnabled = true),
                current.copy(everyTurn = current.readingTags, everyEnabled = false),
                current.withReadingPart(ReadingPart.Files, "文件"),
            )) {
                val reading = model.firstTurnReadingText(NativeChatContract.SessionAuthority)
                val first = previewPhonePrompt(model, true, snapshot)
                assertEquals(reading, first.rows.singleOrNull { it.title == "手机阅读说明" }?.text)
                assertEquals(reading, model.firstTurnReadingText())
                assertEquals(null, model.firstTurnReadingText(NativeChatContract.PlainDesktop))
                val ordinary = previewPhonePrompt(model, false, snapshot)
                assertTrue(ordinary.rows.none { it.title == "手机阅读说明" })
            }
        }
    }

    @Test
    fun attachingAnImageDoesNotExposeTheGuideInTheUserCaption() {
        val preview = previewPhonePrompt(prompts, first = true, snapshot = PhoneContextSnapshot(now))
        val caption = "这些图片里有什么？"
        assertEquals(caption, imageCaption(preview.forMessage(withImages = true) + "\n\n" + caption))
        assertEquals(preview.text, preview.forMessage(withImages = false))
    }
}
