package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TakeoverLocalizationTest {
    private val takeoverKeys =
        listOf(
            R.string.parity_guide_notice_channel_name,
            R.string.parity_guide_notice_ready,
            R.string.parity_guide_notice_watching,
            R.string.parity_guide_notice_operating,
            R.string.parity_phone_control_paused_title,
            R.string.parity_phone_control_pause,
            R.string.parity_phone_control_resume,
            R.string.parity_guide_notice_end,
            R.string.parity_guide_notice_option_title,
            R.string.parity_guide_notice_option_enable,
            R.string.parity_phone_control_pause_reason_manual,
            R.string.parity_phone_control_pause_reason_user_touch,
            R.string.parity_phone_control_pause_reason_user_interaction,
            R.string.parity_phone_control_pause_reason_gesture_cancelled,
            R.string.parity_phone_assist_move_handle,
            R.string.parity_phone_assist_fill_here,
            R.string.parity_phone_assist_read_page,
            R.string.parity_phone_assist_collect,
            R.string.parity_phone_control_stop,
        )

    private val liveBannerKeys =
        listOf(
            R.string.parity_mobile_live_banner_open_grants,
            R.string.parity_mobile_live_banner_stop_desc,
            R.string.parity_mobile_capability_calendar,
            R.string.parity_mobile_capability_reminders,
            R.string.parity_mobile_capability_location,
            R.string.parity_mobile_capability_contacts,
            R.string.parity_mobile_capability_health,
            R.string.parity_mobile_capability_files,
            R.string.parity_mobile_capability_notifications,
            R.string.parity_mobile_capability_device_execution,
            R.string.parity_mobile_status_queued,
            R.string.parity_mobile_status_awaiting_confirmation,
            R.string.parity_mobile_status_running,
            R.string.parity_mobile_status_succeeded,
            R.string.parity_mobile_status_failed,
            R.string.parity_mobile_status_denied,
            R.string.parity_mobile_status_cancelled_by_revocation,
            R.string.parity_mobile_status_cancelled_by_user,
            R.string.parity_mobile_status_timed_out,
            R.string.parity_mobile_op_view_calendar,
            R.string.parity_mobile_op_create_event,
            R.string.parity_mobile_op_list_calendars,
            R.string.parity_mobile_op_find_events,
            R.string.parity_mobile_op_reschedule_event,
            R.string.parity_mobile_op_update_event,
            R.string.parity_mobile_op_delete_event,
            R.string.parity_mobile_op_list_reminders,
            R.string.parity_mobile_op_create_reminder,
            R.string.parity_mobile_op_complete_reminder,
            R.string.parity_mobile_op_update_reminder,
            R.string.parity_mobile_op_list_alarms,
            R.string.parity_mobile_op_create_alarm,
            R.string.parity_mobile_op_cancel_alarm,
            R.string.parity_mobile_op_start_timer,
            R.string.parity_mobile_op_read_location,
            R.string.parity_mobile_op_search_contacts,
            R.string.parity_mobile_op_read_health,
            R.string.parity_mobile_op_log_health,
            R.string.parity_mobile_op_generic,
        )

    private val knownOperations =
        listOf(
            "calendar.events",
            "calendar.create",
            "phone_calendar.list_calendars",
            "phone_calendar.list",
            "phone_calendar.find",
            "phone_calendar.reschedule",
            "phone_calendar.update",
            "phone_calendar.delete",
            "reminders.list",
            "reminders.create",
            "reminders.complete",
            "reminders.update",
            "alarms.list",
            "alarms.create",
            "alarms.cancel",
            "timers.start",
            "location.current",
            "contacts.search",
            "health.summary",
            "health.log",
        )

    private fun containsHan(text: String): Boolean =
        text.codePoints().anyMatch {
            Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN
        }

    private fun containsArabic(text: String): Boolean =
        text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.ARABIC }

    private fun containsJapaneseKana(text: String): Boolean =
        text.codePoints().anyMatch {
            val script = Character.UnicodeScript.of(it)
            script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA
        }

    @Test
    fun guideNoticeStatusesAndPauseReasonsLocalizeAcrossZhEnArAndJa() {
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val enCtx = TestXmlResources.contextFor(HermesLocale.EN)
        val arCtx = TestXmlResources.contextFor(HermesLocale.AR)
        val jaCtx = TestXmlResources.contextFor(HermesLocale.JA)

        assertEquals("已允许操作手机", GuideNoticeStatus.Ready.localizedTitle(zhCtx, HermesLocale.ZH_CN))
        assertEquals("正在查看屏幕", GuideNoticeStatus.Watching.localizedTitle(zhCtx, HermesLocale.ZH_CN))
        assertEquals("正在帮你操作", GuideNoticeStatus.Operating.localizedTitle(zhCtx, HermesLocale.ZH_CN))
        assertEquals("手机操作已暂停", GuideNoticeStatus.Paused.localizedTitle(zhCtx, HermesLocale.ZH_CN))

        assertEquals("Phone control allowed", GuideNoticeStatus.Ready.localizedTitle(enCtx, HermesLocale.EN))
        assertEquals("Viewing screen", GuideNoticeStatus.Watching.localizedTitle(enCtx, HermesLocale.EN))
        assertEquals("Performing actions for you", GuideNoticeStatus.Operating.localizedTitle(enCtx, HermesLocale.EN))
        assertEquals("Phone control paused", GuideNoticeStatus.Paused.localizedTitle(enCtx, HermesLocale.EN))

        for (status in GuideNoticeStatus.entries) {
            val en = status.localizedTitle(enCtx, HermesLocale.EN)
            val ar = status.localizedTitle(arCtx, HermesLocale.AR)
            val ja = status.localizedTitle(jaCtx, HermesLocale.JA)
            assertTrue("EN $status must not contain Han: $en", !containsHan(en))
            assertTrue("AR $status must not contain Han: $ar", !containsHan(ar))
            assertTrue("AR $status must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $status must be localized rather than English fallback", en, ja)
            assertTrue("JA $status must use Japanese script: $ja", containsJapaneseKana(ja))
        }

        for (reason in GuidePauseReason.entries) {
            val zh = reason.localizedLabel(zhCtx, HermesLocale.ZH_CN)
            val en = reason.localizedLabel(enCtx, HermesLocale.EN)
            val ar = reason.localizedLabel(arCtx, HermesLocale.AR)
            val ja = reason.localizedLabel(jaCtx, HermesLocale.JA)
            assertTrue("ZH $reason blank", zh.isNotBlank())
            assertFalse("EN $reason leaked Han: $en", containsHan(en))
            assertFalse("AR $reason leaked Han: $ar", containsHan(ar))
            assertTrue("AR $reason must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $reason must be localized rather than English fallback", en, ja)
            assertTrue("JA $reason must use Japanese script: $ja", containsJapaneseKana(ja))
        }
    }

    @Test
    fun pauseResumeStopAndOverlayActionsHaveZeroChineseLeakOutsideZhAndJa() {
        assertEquals("暂停", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_phone_control_pause))
        assertEquals("继续操作", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_phone_control_resume))
        assertEquals("结束", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_guide_notice_end))
        assertEquals("停止", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_phone_control_stop))
        assertEquals("填入此处", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_phone_assist_fill_here))
        assertEquals("读取本页", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_phone_assist_read_page))
        assertEquals("连读", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_phone_assist_collect))
        assertEquals("完成 · 3", TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_phone_assist_collect_done, 3))

        assertEquals("Pause", TestXmlResources.getString(HermesLocale.EN, R.string.parity_phone_control_pause))
        assertEquals("Resume", TestXmlResources.getString(HermesLocale.EN, R.string.parity_phone_control_resume))
        assertEquals("End", TestXmlResources.getString(HermesLocale.EN, R.string.parity_guide_notice_end))
        assertEquals("Stop", TestXmlResources.getString(HermesLocale.EN, R.string.parity_phone_control_stop))
        assertEquals("Fill here", TestXmlResources.getString(HermesLocale.EN, R.string.parity_phone_assist_fill_here))
        assertEquals("Read page", TestXmlResources.getString(HermesLocale.EN, R.string.parity_phone_assist_read_page))
        assertEquals("Keep reading", TestXmlResources.getString(HermesLocale.EN, R.string.parity_phone_assist_collect))
        assertEquals("Done · 3", TestXmlResources.getString(HermesLocale.EN, R.string.parity_phone_assist_collect_done, 3))

        assertEquals("一時停止", TestXmlResources.getString(HermesLocale.JA, R.string.parity_phone_control_pause))
        assertEquals("操作を再開", TestXmlResources.getString(HermesLocale.JA, R.string.parity_phone_control_resume))
        assertEquals("終了", TestXmlResources.getString(HermesLocale.JA, R.string.parity_guide_notice_end))
        assertEquals("停止", TestXmlResources.getString(HermesLocale.JA, R.string.parity_phone_control_stop))
        assertEquals("ここに入力", TestXmlResources.getString(HermesLocale.JA, R.string.parity_phone_assist_fill_here))
        assertEquals("このページを読み取る", TestXmlResources.getString(HermesLocale.JA, R.string.parity_phone_assist_read_page))
        assertEquals("連続読み取り", TestXmlResources.getString(HermesLocale.JA, R.string.parity_phone_assist_collect))
        assertEquals("完了 · 3", TestXmlResources.getString(HermesLocale.JA, R.string.parity_phone_assist_collect_done, 3))

        for (locale in HermesLocale.explicitLocales) {
            for (resId in takeoverKeys) {
                val text = TestXmlResources.getString(locale, resId)
                assertTrue("$locale $resId must not be blank", text.isNotBlank())
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse("$locale $resId leaked Han: $text", containsHan(text))
                }
                if (locale == HermesLocale.AR) {
                    assertTrue("AR $resId must use Arabic script: $text", containsArabic(text))
                }
            }
            val done = TestXmlResources.getString(locale, R.string.parity_phone_assist_collect_done, 3)
            assertTrue("$locale PHONE_ASSIST_COLLECT_DONE missing formatted count: $done", done.contains("3") || done.contains("٣"))
            if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                assertFalse("$locale PHONE_ASSIST_COLLECT_DONE leaked Han: $done", containsHan(done))
            }
            if (locale == HermesLocale.AR) {
                assertTrue("AR PHONE_ASSIST_COLLECT_DONE must use Arabic script: $done", containsArabic(done))
            }
        }
    }

    @Test
    fun unsupportedAndEmptySystemLocalesFallBackToEnglishWithoutLeakingChinese() {
        val unsupported = resolveEffectiveLocale(HermesLocale.SYSTEM, listOf(Locale.forLanguageTag("th-TH")))
        val empty = resolveEffectiveLocale(HermesLocale.SYSTEM, listOf(Locale.ROOT))
        assertEquals(HermesLocale.EN, unsupported)
        assertEquals(HermesLocale.EN, empty)
        for (resId in takeoverKeys + liveBannerKeys) {
            assertFalse("Fallback $resId leaked Han", containsHan(TestXmlResources.getString(unsupported, resId)))
            assertFalse("Empty fallback $resId leaked Han", containsHan(TestXmlResources.getString(empty, resId)))
        }
    }

    @Test
    fun liveBannerKeysLocalizeAcrossZhEnArAndJaWithPlaceholdersReplaced() {
        val localizedLocales = listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR, HermesLocale.JA)
        for (locale in HermesLocale.explicitLocales) {
            for (resId in liveBannerKeys) {
                val text = TestXmlResources.getString(locale, resId)
                assertTrue("$locale $resId must not be blank", text.isNotBlank())
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse("$locale $resId leaked Han: $text", containsHan(text))
                }
                if (locale == HermesLocale.AR) {
                    assertTrue("AR $resId must use Arabic script: $text", containsArabic(text))
                }
            }
        }
        for (resId in liveBannerKeys) {
            assertNotEquals(
                "JA $resId must be localized rather than English fallback",
                TestXmlResources.getString(HermesLocale.EN, resId),
                TestXmlResources.getString(HermesLocale.JA, resId),
            )
        }
        for (locale in localizedLocales) {
            val ctx = TestXmlResources.contextFor(locale)
            val capability = localizedCapabilityLabel(ctx, MobileCapability.CALENDAR, locale)
            val operation = localizedMobileOperation(ctx, "phone_calendar.list", locale)
            val desc = TestXmlResources.getString(locale, R.string.parity_mobile_live_banner_stop_desc, "default", capability, operation)
            assertTrue("$locale stop desc missing bot name: $desc", desc.contains("default"))
            assertTrue("$locale stop desc missing capability: $desc", desc.contains(capability))
            assertTrue("$locale stop desc missing operation: $desc", desc.contains(operation))
            assertFalse("$locale stop desc left %1\$s: $desc", desc.contains("%1\$s"))
            assertFalse("$locale stop desc left %2\$s: $desc", desc.contains("%2\$s"))
            assertFalse("$locale stop desc left %3\$s: $desc", desc.contains("%3\$s"))
            if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                assertFalse("$locale stop desc leaked Han: $desc", containsHan(desc))
            }
            if (locale == HermesLocale.AR) {
                assertTrue("AR stop desc must isolate bot name: $desc", desc.contains("\u2068default\u2069"))
            }
        }
    }

    @Test
    fun localizedCapabilityStatusAndOperationHelpersCoverAllEntriesWithoutCjkLeak() {
        val zhCtx = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val enCtx = TestXmlResources.contextFor(HermesLocale.EN)
        val arCtx = TestXmlResources.contextFor(HermesLocale.AR)
        val jaCtx = TestXmlResources.contextFor(HermesLocale.JA)
        for (capability in MobileCapability.entries) {
            assertEquals(capability.label, localizedCapabilityLabel(zhCtx, capability, HermesLocale.ZH_CN))
            val en = localizedCapabilityLabel(enCtx, capability, HermesLocale.EN)
            val ar = localizedCapabilityLabel(arCtx, capability, HermesLocale.AR)
            val ja = localizedCapabilityLabel(jaCtx, capability, HermesLocale.JA)
            assertTrue("EN $capability blank", en.isNotBlank())
            assertFalse("EN $capability leaked Han: $en", containsHan(en))
            assertFalse("AR $capability leaked Han: $ar", containsHan(ar))
            assertTrue("AR $capability must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $capability fell back to EN", en, ja)
        }
        for (status in MobileExecutionStatus.entries) {
            assertEquals(status.label, localizedExecutionStatusLabel(zhCtx, status, HermesLocale.ZH_CN))
            val en = localizedExecutionStatusLabel(enCtx, status, HermesLocale.EN)
            val ar = localizedExecutionStatusLabel(arCtx, status, HermesLocale.AR)
            val ja = localizedExecutionStatusLabel(jaCtx, status, HermesLocale.JA)
            assertTrue("EN $status blank", en.isNotBlank())
            assertFalse("EN $status leaked Han: $en", containsHan(en))
            assertFalse("AR $status leaked Han: $ar", containsHan(ar))
            assertTrue("AR $status must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $status fell back to EN", en, ja)
        }
        for (operation in knownOperations) {
            assertEquals(describeMobileOperation(operation), localizedMobileOperation(zhCtx, operation, HermesLocale.ZH_CN))
            val en = localizedMobileOperation(enCtx, operation, HermesLocale.EN)
            val ar = localizedMobileOperation(arCtx, operation, HermesLocale.AR)
            val ja = localizedMobileOperation(jaCtx, operation, HermesLocale.JA)
            assertTrue("EN $operation blank", en.isNotBlank())
            assertFalse("EN $operation leaked Han: $en", containsHan(en))
            assertFalse("AR $operation leaked Han: $ar", containsHan(ar))
            assertTrue("AR $operation must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $operation fell back to EN", en, ja)
        }
        assertEquals(
            localizedMobileOperation(enCtx, "phone_calendar.list", HermesLocale.EN),
            localizedMobileOperation(enCtx, "  PHONE_CALENDAR.LIST  ", HermesLocale.EN),
        )
        assertEquals(
            describeMobileOperation("custom.unknown"),
            localizedMobileOperation(zhCtx, "custom.unknown", HermesLocale.ZH_CN),
        )
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR, HermesLocale.JA)) {
            val generic = localizedMobileOperation(TestXmlResources.contextFor(locale), "custom.unknown", locale)
            assertEquals(TestXmlResources.getString(locale, R.string.parity_mobile_op_generic), generic)
            if (locale != HermesLocale.JA) {
                assertFalse("$locale generic leaked Han: $generic", containsHan(generic))
            }
        }
    }
}
