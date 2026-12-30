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
            AppStringKey.GUIDE_NOTICE_CHANNEL_NAME,
            AppStringKey.GUIDE_NOTICE_READY,
            AppStringKey.GUIDE_NOTICE_WATCHING,
            AppStringKey.GUIDE_NOTICE_OPERATING,
            AppStringKey.PHONE_CONTROL_PAUSED_TITLE,
            AppStringKey.PHONE_CONTROL_PAUSE,
            AppStringKey.PHONE_CONTROL_RESUME,
            AppStringKey.GUIDE_NOTICE_END,
            AppStringKey.GUIDE_NOTICE_OPTION_TITLE,
            AppStringKey.GUIDE_NOTICE_OPTION_ENABLE,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_MANUAL,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_USER_TOUCH,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_USER_INTERACTION,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_GESTURE_CANCELLED,
            AppStringKey.PHONE_ASSIST_MOVE_HANDLE,
            AppStringKey.PHONE_ASSIST_FILL_HERE,
            AppStringKey.PHONE_ASSIST_READ_PAGE,
            AppStringKey.PHONE_ASSIST_COLLECT,
            AppStringKey.PHONE_CONTROL_STOP,
        )

    private val liveBannerKeys =
        listOf(
            AppStringKey.MOBILE_LIVE_BANNER_OPEN_GRANTS,
            AppStringKey.MOBILE_LIVE_BANNER_STOP_DESC,
            AppStringKey.MOBILE_CAPABILITY_CALENDAR,
            AppStringKey.MOBILE_CAPABILITY_REMINDERS,
            AppStringKey.MOBILE_CAPABILITY_LOCATION,
            AppStringKey.MOBILE_CAPABILITY_CONTACTS,
            AppStringKey.MOBILE_CAPABILITY_HEALTH,
            AppStringKey.MOBILE_CAPABILITY_FILES,
            AppStringKey.MOBILE_CAPABILITY_NOTIFICATIONS,
            AppStringKey.MOBILE_CAPABILITY_DEVICE_EXECUTION,
            AppStringKey.MOBILE_STATUS_QUEUED,
            AppStringKey.MOBILE_STATUS_AWAITING_CONFIRMATION,
            AppStringKey.MOBILE_STATUS_RUNNING,
            AppStringKey.MOBILE_STATUS_SUCCEEDED,
            AppStringKey.MOBILE_STATUS_FAILED,
            AppStringKey.MOBILE_STATUS_DENIED,
            AppStringKey.MOBILE_STATUS_CANCELLED_BY_REVOCATION,
            AppStringKey.MOBILE_STATUS_CANCELLED_BY_USER,
            AppStringKey.MOBILE_STATUS_TIMED_OUT,
            AppStringKey.MOBILE_OP_VIEW_CALENDAR,
            AppStringKey.MOBILE_OP_CREATE_EVENT,
            AppStringKey.MOBILE_OP_LIST_CALENDARS,
            AppStringKey.MOBILE_OP_FIND_EVENTS,
            AppStringKey.MOBILE_OP_RESCHEDULE_EVENT,
            AppStringKey.MOBILE_OP_UPDATE_EVENT,
            AppStringKey.MOBILE_OP_DELETE_EVENT,
            AppStringKey.MOBILE_OP_LIST_REMINDERS,
            AppStringKey.MOBILE_OP_CREATE_REMINDER,
            AppStringKey.MOBILE_OP_COMPLETE_REMINDER,
            AppStringKey.MOBILE_OP_UPDATE_REMINDER,
            AppStringKey.MOBILE_OP_LIST_ALARMS,
            AppStringKey.MOBILE_OP_CREATE_ALARM,
            AppStringKey.MOBILE_OP_CANCEL_ALARM,
            AppStringKey.MOBILE_OP_START_TIMER,
            AppStringKey.MOBILE_OP_READ_LOCATION,
            AppStringKey.MOBILE_OP_SEARCH_CONTACTS,
            AppStringKey.MOBILE_OP_READ_HEALTH,
            AppStringKey.MOBILE_OP_LOG_HEALTH,
            AppStringKey.MOBILE_OP_GENERIC,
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
        assertEquals("已允许操作手机", GuideNoticeStatus.Ready.localizedTitle(HermesLocale.ZH_CN))
        assertEquals("正在查看屏幕", GuideNoticeStatus.Watching.localizedTitle(HermesLocale.ZH_CN))
        assertEquals("正在帮你操作", GuideNoticeStatus.Operating.localizedTitle(HermesLocale.ZH_CN))
        assertEquals("手机操作已暂停", GuideNoticeStatus.Paused.localizedTitle(HermesLocale.ZH_CN))

        assertEquals("Phone control allowed", GuideNoticeStatus.Ready.localizedTitle(HermesLocale.EN))
        assertEquals("Viewing screen", GuideNoticeStatus.Watching.localizedTitle(HermesLocale.EN))
        assertEquals("Performing actions for you", GuideNoticeStatus.Operating.localizedTitle(HermesLocale.EN))
        assertEquals("Phone control paused", GuideNoticeStatus.Paused.localizedTitle(HermesLocale.EN))

        for (status in GuideNoticeStatus.entries) {
            val en = status.localizedTitle(HermesLocale.EN)
            val ar = status.localizedTitle(HermesLocale.AR)
            val ja = status.localizedTitle(HermesLocale.JA)
            assertTrue("EN $status must not contain Han: $en", !containsHan(en))
            assertTrue("AR $status must not contain Han: $ar", !containsHan(ar))
            assertTrue("AR $status must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $status must be localized rather than English fallback", en, ja)
            assertTrue("JA $status must use Japanese script: $ja", containsJapaneseKana(ja))
        }

        for (reason in GuidePauseReason.entries) {
            val zh = reason.localizedLabel(HermesLocale.ZH_CN)
            val en = reason.localizedLabel(HermesLocale.EN)
            val ar = reason.localizedLabel(HermesLocale.AR)
            val ja = reason.localizedLabel(HermesLocale.JA)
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
        assertEquals("暂停", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.PHONE_CONTROL_PAUSE))
        assertEquals("继续操作", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.PHONE_CONTROL_RESUME))
        assertEquals("结束", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.GUIDE_NOTICE_END))
        assertEquals("停止", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.PHONE_CONTROL_STOP))
        assertEquals("填入此处", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.PHONE_ASSIST_FILL_HERE))
        assertEquals("读取本页", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.PHONE_ASSIST_READ_PAGE))
        assertEquals("连读", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.PHONE_ASSIST_COLLECT))
        assertEquals("完成 · 3", AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.PHONE_ASSIST_COLLECT_DONE, 3))

        assertEquals("Pause", AppStrings.resolve(HermesLocale.EN, AppStringKey.PHONE_CONTROL_PAUSE))
        assertEquals("Resume", AppStrings.resolve(HermesLocale.EN, AppStringKey.PHONE_CONTROL_RESUME))
        assertEquals("End", AppStrings.resolve(HermesLocale.EN, AppStringKey.GUIDE_NOTICE_END))
        assertEquals("Stop", AppStrings.resolve(HermesLocale.EN, AppStringKey.PHONE_CONTROL_STOP))
        assertEquals("Fill here", AppStrings.resolve(HermesLocale.EN, AppStringKey.PHONE_ASSIST_FILL_HERE))
        assertEquals("Read page", AppStrings.resolve(HermesLocale.EN, AppStringKey.PHONE_ASSIST_READ_PAGE))
        assertEquals("Keep reading", AppStrings.resolve(HermesLocale.EN, AppStringKey.PHONE_ASSIST_COLLECT))
        assertEquals("Done · 3", AppStrings.resolve(HermesLocale.EN, AppStringKey.PHONE_ASSIST_COLLECT_DONE, 3))

        assertEquals("一時停止", AppStrings.resolve(HermesLocale.JA, AppStringKey.PHONE_CONTROL_PAUSE))
        assertEquals("操作を再開", AppStrings.resolve(HermesLocale.JA, AppStringKey.PHONE_CONTROL_RESUME))
        assertEquals("終了", AppStrings.resolve(HermesLocale.JA, AppStringKey.GUIDE_NOTICE_END))
        assertEquals("停止", AppStrings.resolve(HermesLocale.JA, AppStringKey.PHONE_CONTROL_STOP))
        assertEquals("ここに入力", AppStrings.resolve(HermesLocale.JA, AppStringKey.PHONE_ASSIST_FILL_HERE))
        assertEquals("このページを読み取る", AppStrings.resolve(HermesLocale.JA, AppStringKey.PHONE_ASSIST_READ_PAGE))
        assertEquals("連続読み取り", AppStrings.resolve(HermesLocale.JA, AppStringKey.PHONE_ASSIST_COLLECT))
        assertEquals("完了 · 3", AppStrings.resolve(HermesLocale.JA, AppStringKey.PHONE_ASSIST_COLLECT_DONE, 3))

        for (locale in HermesLocale.explicitLocales) {
            for (key in takeoverKeys) {
                val text = AppStrings.resolve(locale, key)
                assertTrue("$locale $key must not be blank", text.isNotBlank())
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse("$locale $key leaked Han: $text", containsHan(text))
                }
                if (locale == HermesLocale.AR) {
                    assertTrue("AR $key must use Arabic script: $text", containsArabic(text))
                }
            }
            val done = AppStrings.resolve(locale, AppStringKey.PHONE_ASSIST_COLLECT_DONE, 3)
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
        for (key in takeoverKeys + liveBannerKeys) {
            assertFalse("Fallback $key leaked Han", containsHan(AppStrings.resolve(unsupported, key)))
            assertFalse("Empty fallback $key leaked Han", containsHan(AppStrings.resolve(empty, key)))
        }
    }

    @Test
    fun liveBannerKeysLocalizeAcrossZhEnArAndJaWithPlaceholdersReplaced() {
        val localizedLocales = listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR, HermesLocale.JA)
        for (locale in HermesLocale.explicitLocales) {
            for (key in liveBannerKeys) {
                val text = AppStrings.resolve(locale, key)
                assertTrue("$locale $key must not be blank", text.isNotBlank())
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse("$locale $key leaked Han: $text", containsHan(text))
                }
                if (locale == HermesLocale.AR) {
                    assertTrue("AR $key must use Arabic script: $text", containsArabic(text))
                }
            }
        }
        for (key in liveBannerKeys) {
            assertNotEquals(
                "JA $key must be localized rather than English fallback",
                AppStrings.resolve(HermesLocale.EN, key),
                AppStrings.resolve(HermesLocale.JA, key),
            )
        }
        for (locale in localizedLocales) {
            val capability = localizedCapabilityLabel(MobileCapability.CALENDAR, locale)
            val operation = localizedMobileOperation("phone_calendar.list", locale)
            val desc = AppStrings.resolve(locale, AppStringKey.MOBILE_LIVE_BANNER_STOP_DESC, "default", capability, operation)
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
        for (capability in MobileCapability.entries) {
            assertEquals(capability.label, localizedCapabilityLabel(capability, HermesLocale.ZH_CN))
            val en = localizedCapabilityLabel(capability, HermesLocale.EN)
            val ar = localizedCapabilityLabel(capability, HermesLocale.AR)
            val ja = localizedCapabilityLabel(capability, HermesLocale.JA)
            assertTrue("EN $capability blank", en.isNotBlank())
            assertFalse("EN $capability leaked Han: $en", containsHan(en))
            assertFalse("AR $capability leaked Han: $ar", containsHan(ar))
            assertTrue("AR $capability must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $capability fell back to EN", en, ja)
        }
        for (status in MobileExecutionStatus.entries) {
            assertEquals(status.label, localizedExecutionStatusLabel(status, HermesLocale.ZH_CN))
            val en = localizedExecutionStatusLabel(status, HermesLocale.EN)
            val ar = localizedExecutionStatusLabel(status, HermesLocale.AR)
            val ja = localizedExecutionStatusLabel(status, HermesLocale.JA)
            assertTrue("EN $status blank", en.isNotBlank())
            assertFalse("EN $status leaked Han: $en", containsHan(en))
            assertFalse("AR $status leaked Han: $ar", containsHan(ar))
            assertTrue("AR $status must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $status fell back to EN", en, ja)
        }
        for (operation in knownOperations) {
            assertEquals(describeMobileOperation(operation), localizedMobileOperation(operation, HermesLocale.ZH_CN))
            val en = localizedMobileOperation(operation, HermesLocale.EN)
            val ar = localizedMobileOperation(operation, HermesLocale.AR)
            val ja = localizedMobileOperation(operation, HermesLocale.JA)
            assertTrue("EN $operation blank", en.isNotBlank())
            assertFalse("EN $operation leaked Han: $en", containsHan(en))
            assertFalse("AR $operation leaked Han: $ar", containsHan(ar))
            assertTrue("AR $operation must use Arabic script: $ar", containsArabic(ar))
            assertNotEquals("JA $operation fell back to EN", en, ja)
        }
        assertEquals(
            localizedMobileOperation("phone_calendar.list", HermesLocale.EN),
            localizedMobileOperation("  PHONE_CALENDAR.LIST  ", HermesLocale.EN),
        )
        assertEquals(
            describeMobileOperation("custom.unknown"),
            localizedMobileOperation("custom.unknown", HermesLocale.ZH_CN),
        )
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR, HermesLocale.JA)) {
            val generic = localizedMobileOperation("custom.unknown", locale)
            assertEquals(AppStrings.resolve(locale, AppStringKey.MOBILE_OP_GENERIC), generic)
            if (locale != HermesLocale.JA) {
                assertFalse("$locale generic leaked Han: $generic", containsHan(generic))
            }
        }
    }
}
