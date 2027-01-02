package app.hermes.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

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
}
