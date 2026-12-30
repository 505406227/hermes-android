package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneControlPausedBannerTest {
    private val expectedReasons =
        mapOf(
            GuidePauseReason.Manual to Triple("已手动暂停", "Paused manually", "تم الإيقاف يدويًا"),
            GuidePauseReason.UserTouch to Triple("检测到你的触碰", "Touch detected", "تم اكتشاف لمسك"),
            GuidePauseReason.UserInteraction to Triple("检测到你的操作", "Interaction detected", "تم اكتشاف تفاعلك"),
            GuidePauseReason.GestureCancelled to Triple("手势已被打断", "Gesture interrupted", "تمت مقاطعة الإيماءة"),
        )

    private val expectedResume =
        mapOf(
            HermesLocale.ZH_CN to "继续操作",
            HermesLocale.EN to "Resume",
            HermesLocale.AR to "متابعة",
        )

    private val expectedStop =
        mapOf(
            HermesLocale.ZH_CN to "停止",
            HermesLocale.EN to "Stop",
            HermesLocale.AR to "إيقاف",
        )

    private val bannerKeys =
        listOf(
            AppStringKey.PHONE_CONTROL_PAUSED_BANNER,
            AppStringKey.PHONE_CONTROL_RESUME,
            AppStringKey.PHONE_CONTROL_STOP,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_MANUAL,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_USER_TOUCH,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_USER_INTERACTION,
            AppStringKey.PHONE_CONTROL_PAUSE_REASON_GESTURE_CANCELLED,
        )

    @Test
    fun allPauseReasonsResolveExactLocalizedLabelsAcrossZhEnAr() {
        assertEquals(expectedReasons.keys, GuidePauseReason.entries.toSet())
        for (reason in GuidePauseReason.entries) {
            val (zh, en, ar) = expectedReasons.getValue(reason)
            assertEquals(zh, reason.localizedLabel(HermesLocale.ZH_CN))
            assertEquals(en, reason.localizedLabel(HermesLocale.EN))
            assertEquals(ar, reason.localizedLabel(HermesLocale.AR))
        }
    }

    @Test
    fun pausedBannerResumeAndStopResolveCleanlyAcrossZhEnAr() {
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            val resume = AppStrings.resolve(locale, AppStringKey.PHONE_CONTROL_RESUME)
            val stop = AppStrings.resolve(locale, AppStringKey.PHONE_CONTROL_STOP)
            assertEquals(expectedResume.getValue(locale), resume)
            assertEquals(expectedStop.getValue(locale), stop)
            assertNoHanIfNonZh(locale, "PHONE_CONTROL_RESUME", resume)
            assertNoHanIfNonZh(locale, "PHONE_CONTROL_STOP", stop)
            assertStrongArabicRtlIfAr(locale, "PHONE_CONTROL_RESUME", resume)
            assertStrongArabicRtlIfAr(locale, "PHONE_CONTROL_STOP", stop)

            for (reason in GuidePauseReason.entries) {
                val reasonLabel = reason.localizedLabel(locale)
                val banner = AppStrings.resolve(locale, AppStringKey.PHONE_CONTROL_PAUSED_BANNER, reasonLabel)
                val expectedBanner =
                    when (locale) {
                        HermesLocale.ZH_CN -> "手机操作已暂停 · $reasonLabel"
                        HermesLocale.EN -> "Phone control paused · $reasonLabel"
                        HermesLocale.AR -> "تم إيقاف التحكم بالهاتف مؤقتًا · $reasonLabel"
                        else -> error("Unexpected locale: $locale")
                    }
                assertEquals(expectedBanner, banner)
                assertTrue(reasonLabel.isNotBlank())
                assertTrue(reasonLabel in banner)
                assertFalse(banner.contains('%'))
                assertNoHanIfNonZh(locale, "$reason label", reasonLabel)
                assertNoHanIfNonZh(locale, "$reason banner", banner)
                assertStrongArabicRtlIfAr(locale, "$reason label", reasonLabel)
                assertStrongArabicRtlIfAr(locale, "$reason banner", banner)
            }

            for (key in bannerKeys) {
                val raw = AppStrings.resolve(locale, key)
                assertTrue(raw.isNotBlank())
                assertNoHanIfNonZh(locale, key.name, raw)
                assertStrongArabicRtlIfAr(locale, key.name, raw)
            }
        }
    }

    private fun assertNoHanIfNonZh(
        locale: HermesLocale,
        label: String,
        value: String,
    ) {
        if (locale == HermesLocale.ZH_CN) return
        val hanChars = value.filter { ch -> ch in '一'..'龥' }
        assertTrue("$locale $label contains Han ($hanChars): $value", hanChars.isEmpty())
    }

    private fun assertStrongArabicRtlIfAr(
        locale: HermesLocale,
        label: String,
        value: String,
    ) {
        if (locale != HermesLocale.AR) return
        assertTrue("$label is empty", value.isNotEmpty())
        val first = value.first()
        assertEquals(
            "Expected strong RTL Arabic start char for $label, got '$first' (U+${first.code.toString(16)}) in: $value",
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC.toInt(),
            Character.getDirectionality(first).toInt(),
        )
    }
}
