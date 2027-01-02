package app.hermes.android

import android.content.res.Configuration
import android.os.LocaleList
import android.view.View
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Verifies #1752/#1758 accessibility disclosure truth across locales and #1742 Arabic widget quantities.
 */
@RunWith(AndroidJUnit4::class)
class PhoneAssistAndWidgetLocaleDeviceTest {
    @Test
    fun phoneAssistDescriptionMatchesRealControlsAndOmitsRetiredOrDisconnectedClaims() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val zh = ctx.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.phone_assist_description)
        val en = ctx.forHermesLocale(HermesLocale.EN).getString(R.string.phone_assist_description)
        val ar = ctx.forHermesLocale(HermesLocale.AR).getString(R.string.phone_assist_description)

        assertTrue(zh.isNotBlank() && en.isNotBlank() && ar.isNotBlank())
        assertFalse(zh.contains("主动说话"))
        assertFalse(zh.contains("主动框选"))
        assertFalse(zh.contains("填入回复"))
        assertTrue(zh.contains("通知") && zh.contains("关闭气泡") && zh.contains("锁屏"))

        assertFalse(en.contains("live assistance", ignoreCase = true))
        assertFalse(en.contains("select a region yourself", ignoreCase = true))
        assertFalse(en.contains("paste replies", ignoreCase = true))
        assertTrue(en.contains("notification") && en.contains("Dismissing the bubble") && en.contains("locks"))

        assertFalse(ar.contains("إرفاقها صراحة"))
        assertFalse(ar.contains("لصق الردود"))
        assertTrue(ar.contains("الإشعار") && ar.contains("إغلاق الفقاعة") && ar.contains("قفل الشاشة"))

        val localizedChecks =
            listOf(
                Triple(
                    HermesLocale.DE,
                    listOf("Benachrichtigung", "Schließen der Sprechblase", "gesperrt"),
                    listOf("Live-Hilfe", "selbst einen Bereich auswählen", "Antworten einfügen"),
                ),
                Triple(
                    HermesLocale.ES,
                    listOf("notificación", "Descartar la burbuja", "bloquear la pantalla"),
                    listOf("asistencia en vivo", "selecciona una región", "pegar respuestas"),
                ),
                Triple(
                    HermesLocale.FR,
                    listOf("notification", "Fermer la bulle", "verrouillage de l’écran"),
                    listOf("assistance en direct", "sélectionnez une zone", "coller des réponses"),
                ),
                Triple(
                    HermesLocale.JA,
                    listOf("通知", "バブルを閉じても", "ロック"),
                    listOf("ライブアシスト", "自分で範囲を選択", "返信を貼り付け"),
                ),
                Triple(
                    HermesLocale.KO,
                    listOf("알림", "말풍선을 닫아도", "잠기면"),
                    listOf("실시간 지원", "직접 영역을 선택", "답변 붙여넣기"),
                ),
                Triple(
                    HermesLocale.PT_BR,
                    listOf("notificação", "Dispensar o balão", "bloqueada"),
                    listOf("assistência ao vivo", "selecione uma região", "colar respostas"),
                ),
            )
        for ((locale, requiredPhrases, retiredPhrases) in localizedChecks) {
            val localized = ctx.forHermesLocale(locale).getString(R.string.phone_assist_description)
            assertTrue("$locale phone_assist_description blank", localized.isNotBlank())
            assertNotEquals("$locale phone_assist_description fell back to EN", en, localized)
            if (locale != HermesLocale.JA) {
                assertFalse(
                    "$locale phone_assist_description leaked Han: $localized",
                    localized.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                )
            }
            for (phrase in requiredPhrases) {
                assertTrue("$locale phone_assist_description missing '$phrase': $localized", localized.contains(phrase))
            }
            for (phrase in retiredPhrases) {
                assertFalse(
                    "$locale phone_assist_description retained retired claim '$phrase': $localized",
                    localized.contains(phrase, ignoreCase = true),
                )
            }
        }
    }

    @Test
    fun arabicWidgetUnreadQuantitiesCoverZeroOneTwoFewManyAndHundredOne() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val arRes = ctx.forHermesLocale(HermesLocale.AR).resources
        // Product rule: count == 0 shows plain Messages label without unread plural suffix.
        assertEquals("الرسائل", arRes.getString(R.string.workspace_widget_messages))

        val one = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 1, 1)
        val two = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 2, 2)
        val seven = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 7, 7)
        val eleven = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 11, 11)
        val hundredOne = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 101, 101)

        assertTrue(one.contains("رسالة واحدة") && one.contains("غير مقروءة"))
        assertTrue(two.contains("رسالتان") && two.contains("غير مقروءتين"))
        assertTrue((seven.contains("7") || seven.contains("٧")) && seven.contains("رسائل"))
        assertTrue((eleven.contains("11") || eleven.contains("١١")) && eleven.contains("رسالة"))
        assertTrue((hundredOne.contains("101") || hundredOne.contains("١٠١")) && hundredOne.contains("رسالة"))
        assertTrue(seven.contains("غير مقروءة") && eleven.contains("غير مقروءة") && hundredOne.contains("غير مقروءة"))
    }

    @Test
    fun singleLocaleContextPinsAllNineLocalesAndFallsBackUnsupportedSystemLocaleToEnglish() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val enSettings = ctx.forHermesLocale(HermesLocale.EN).getString(R.string.parity_nav_settings)
        val zhSettings = ctx.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.parity_nav_settings)
        assertNotEquals(enSettings, zhSettings)

        val multiParentConfig =
            Configuration(ctx.resources.configuration).apply {
                setLocales(LocaleList(Locale.forLanguageTag("fr-FR"), Locale.SIMPLIFIED_CHINESE))
            }
        val multiParent = ctx.createConfigurationContext(multiParentConfig)

        for (locale in HermesLocale.explicitLocales) {
            val localized = ctx.forHermesLocale(locale)
            val locales = localized.resources.configuration.locales
            assertEquals("$locale must pin exactly one locale", 1, locales.size())
            assertEquals(
                "$locale primary language mismatch",
                locale.pinnedResourceLocale().language,
                locales.get(0).language,
            )
            val expectedDir =
                if (locale == HermesLocale.AR) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            assertEquals(
                "$locale layoutDirection mismatch",
                expectedDir,
                localized.resources.configuration.layoutDirection,
            )
            assertEquals(
                "$locale Compose LayoutDirection mismatch",
                if (locale == HermesLocale.AR) LayoutDirection.Rtl else LayoutDirection.Ltr,
                resolveLayoutDirection(locale, listOf(Locale.US)),
            )

            val fromMulti = multiParent.forHermesLocale(locale)
            assertEquals(
                "$locale from multi-locale parent must stay size 1",
                1,
                fromMulti.resources.configuration.locales
                    .size(),
            )
            assertEquals(
                "$locale from multi-locale parent leaked secondary",
                locale.pinnedResourceLocale().language,
                fromMulti.resources.configuration.locales
                    .get(0)
                    .language,
            )
        }

        val svConfig =
            Configuration(ctx.resources.configuration).apply {
                setLocales(LocaleList(Locale.forLanguageTag("sv-SE")))
            }
        val svCtx = ctx.createConfigurationContext(svConfig)
        assertEquals(enSettings, svCtx.getString(R.string.parity_nav_settings))
        val svResolved = svCtx.forHermesLocale(HermesLocale.SYSTEM)
        assertEquals(
            1,
            svResolved.resources.configuration.locales
                .size(),
        )
        assertEquals(
            "en",
            svResolved.resources.configuration.locales
                .get(0)
                .language,
        )
        assertEquals(View.LAYOUT_DIRECTION_LTR, svResolved.resources.configuration.layoutDirection)
        assertEquals(enSettings, svResolved.getString(R.string.parity_nav_settings))
        assertNotEquals(zhSettings, svResolved.getString(R.string.parity_nav_settings))

        val svWithZhConfig =
            Configuration(ctx.resources.configuration).apply {
                setLocales(LocaleList(Locale.forLanguageTag("sv-SE"), Locale.SIMPLIFIED_CHINESE))
            }
        val svWithZhResolved = ctx.createConfigurationContext(svWithZhConfig).forHermesLocale(HermesLocale.SYSTEM)
        assertEquals(
            1,
            svWithZhResolved.resources.configuration.locales
                .size(),
        )
        assertEquals(
            "en",
            svWithZhResolved.resources.configuration.locales
                .get(0)
                .language,
        )
        assertEquals(enSettings, svWithZhResolved.getString(R.string.parity_nav_settings))
        assertEquals(
            ctx.forHermesLocale(HermesLocale.EN).getString(R.string.progress_channel_name),
            svWithZhResolved.getString(R.string.progress_channel_name),
        )
    }

    @Test
    fun wave11PluralsCoverAllNineLocalesIncludingRomanceManyAndArabicSixForms() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        for (locale in HermesLocale.explicitLocales) {
            val res = ctx.forHermesLocale(locale).resources
            for (n in listOf(0, 1, 2, 3, 11, 100, 1_000_000)) {
                val calls = res.getQuantityString(R.plurals.progress_tool_calls, n, n)
                assertTrue("$locale progress_tool_calls[$n] blank", calls.isNotBlank())
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse(
                        "$locale progress_tool_calls[$n] leaked Han: $calls",
                        calls.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                }
                if (locale != HermesLocale.AR) {
                    assertTrue("$locale progress_tool_calls[$n] missing $n: $calls", calls.contains("$n"))
                }
                val jobs = res.getQuantityString(R.plurals.approval_jobs_more_with_base, n, "Cron", n)
                assertTrue("$locale approval_jobs_more_with_base[$n] missing base: $jobs", jobs.contains("Cron"))
                val bubble = res.getQuantityString(R.plurals.approval_jobs_more_bubble_with_base, n, "Cron", n)
                assertTrue("$locale approval_jobs_more_bubble_with_base[$n] missing base: $bubble", bubble.contains("Cron"))
                if (locale != HermesLocale.AR) {
                    assertTrue("$locale approval_jobs_more_with_base[$n] missing $n: $jobs", jobs.contains("$n"))
                    assertTrue("$locale approval_jobs_more_bubble_with_base[$n] missing $n: $bubble", bubble.contains("$n"))
                }
            }
        }

        val frRes = ctx.forHermesLocale(HermesLocale.FR).resources
        assertTrue(frRes.getQuantityString(R.plurals.progress_tool_calls, 0, 0).contains("appel d’outil"))
        assertTrue(frRes.getQuantityString(R.plurals.progress_tool_calls, 1, 1).contains("appel d’outil"))
        assertTrue(frRes.getQuantityString(R.plurals.progress_tool_calls, 2, 2).contains("appels d’outils"))
        assertTrue(frRes.getQuantityString(R.plurals.progress_tool_calls, 1_000_000, 1_000_000).contains("appels d’outils"))

        val ptRes = ctx.forHermesLocale(HermesLocale.PT_BR).resources
        assertTrue(ptRes.getQuantityString(R.plurals.progress_tool_calls, 0, 0).contains("chamada de ferramenta"))
        assertTrue(ptRes.getQuantityString(R.plurals.progress_tool_calls, 1, 1).contains("chamada de ferramenta"))
        assertTrue(ptRes.getQuantityString(R.plurals.progress_tool_calls, 2, 2).contains("chamadas de ferramentas"))
        assertTrue(ptRes.getQuantityString(R.plurals.progress_tool_calls, 1_000_000, 1_000_000).contains("chamadas de ferramentas"))

        val esRes = ctx.forHermesLocale(HermesLocale.ES).resources
        assertTrue(esRes.getQuantityString(R.plurals.progress_tool_calls, 0, 0).contains("llamadas a herramientas"))
        assertTrue(esRes.getQuantityString(R.plurals.progress_tool_calls, 1, 1).contains("llamada a herramienta"))
        assertTrue(esRes.getQuantityString(R.plurals.progress_tool_calls, 1_000_000, 1_000_000).contains("llamadas a herramientas"))

        val arRes = ctx.forHermesLocale(HermesLocale.AR).resources
        assertEquals("لا توجد استدعاءات أدوات", arRes.getQuantityString(R.plurals.progress_tool_calls, 0, 0))
        assertEquals("استدعاء أداة واحد", arRes.getQuantityString(R.plurals.progress_tool_calls, 1, 1))
        assertEquals("استدعاءا أداة", arRes.getQuantityString(R.plurals.progress_tool_calls, 2, 2))
        val arThree = arRes.getQuantityString(R.plurals.progress_tool_calls, 3, 3)
        val arEleven = arRes.getQuantityString(R.plurals.progress_tool_calls, 11, 11)
        val arHundred = arRes.getQuantityString(R.plurals.progress_tool_calls, 100, 100)
        assertTrue((arThree.contains("3") || arThree.contains("٣")) && arThree.contains("استدعاءات أدوات"))
        assertTrue((arEleven.contains("11") || arEleven.contains("١١")) && arEleven.contains("استدعاء أداة"))
        assertTrue((arHundred.contains("100") || arHundred.contains("١٠٠")) && arHundred.contains("استدعاء أداة"))
    }

    @Test
    fun wave11StringsAndAgentProgressCopySwitchCleanlyAcrossAllNineLocales() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wave11ResIds =
            listOf(
                R.string.progress_channel_name,
                R.string.sharing_action_deny,
                R.string.grants_phone_running_manage,
                R.string.approval_title_edit,
                R.string.chat_misc_sidebar_tab_private,
                R.string.sys_misc_share_title,
            )
        val leadEntry =
            AgentProgressEntry(
                profileKey = "default",
                agentLabel = "Hermes",
                sessionKey = "s1",
                stage = AgentLiveStage.TOOL,
                toolCalls = 2,
                attentionNeeded = false,
                fromRelay = false,
                stoppable = true,
            )
        val enRes = ctx.forHermesLocale(HermesLocale.EN).resources
        val enValues = wave11ResIds.map { enRes.getString(it) }
        val enChannel = AgentProgressCopy.channelName(HermesLocale.EN, ctx)
        val enTitle = AgentProgressCopy.title(leadEntry, 0, 1, HermesLocale.EN, ctx)
        val enToolCalls = AgentProgressCopy.toolCallsLabel(2, HermesLocale.EN, ctx)

        for (locale in HermesLocale.explicitLocales) {
            val localized = ctx.forHermesLocale(locale)
            for ((idx, resId) in wave11ResIds.withIndex()) {
                val text = localized.getString(resId)
                assertTrue("$locale res#$idx blank", text.isNotBlank())
                if (locale != HermesLocale.EN) {
                    assertNotEquals("$locale res#$idx fell back to EN", enValues[idx], text)
                }
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse(
                        "$locale res#$idx leaked Han: $text",
                        text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                }
            }
            val channel = AgentProgressCopy.channelName(locale, ctx)
            val title = AgentProgressCopy.title(leadEntry, 0, 1, locale, ctx)
            val toolCalls = AgentProgressCopy.toolCallsLabel(2, locale, ctx)
            assertEquals(localized.getString(R.string.progress_channel_name), channel)
            assertTrue("$locale title missing Hermes: $title", title.startsWith("Hermes"))
            assertTrue("$locale toolCalls blank", toolCalls.isNotBlank())
            if (locale != HermesLocale.EN) {
                assertNotEquals("$locale channel fell back to EN", enChannel, channel)
                assertNotEquals("$locale title fell back to EN", enTitle, title)
                assertNotEquals("$locale toolCalls fell back to EN", enToolCalls, toolCalls)
            }
        }

        // Dynamic switching sequence: ZH_CN -> AR -> DE -> FR -> JA -> EN.
        val sequence =
            listOf(
                HermesLocale.ZH_CN to "任务实时进度",
                HermesLocale.AR to "التقدم المباشر للمهام",
                HermesLocale.DE to "Echtzeit-Fortschritt",
                HermesLocale.FR to "Suivi en direct",
                HermesLocale.JA to "タスクのリアルタイム進捗",
                HermesLocale.EN to "Live task progress",
            )
        for ((locale, expectedChannel) in sequence) {
            val localized = ctx.forHermesLocale(locale)
            assertEquals("$locale channel mismatch", expectedChannel, AgentProgressCopy.channelName(locale, ctx))
            val expectedDir =
                if (locale == HermesLocale.AR) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            assertEquals(
                "$locale layout direction mismatch",
                expectedDir,
                localized.resources.configuration.layoutDirection,
            )
        }
    }
}
