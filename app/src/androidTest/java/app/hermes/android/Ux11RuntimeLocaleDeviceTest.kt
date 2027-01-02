package app.hermes.android

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Ux11RuntimeLocaleDeviceTest {
    @Test
    fun forHermesLocalePinsLayoutDirectionAndProcessTextLabelAcrossZhEnAndAr() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val zh = ctx.forHermesLocale(HermesLocale.ZH_CN)
        val en = ctx.forHermesLocale(HermesLocale.EN)
        val ar = ctx.forHermesLocale(HermesLocale.AR)

        assertEquals(View.LAYOUT_DIRECTION_LTR, zh.resources.configuration.layoutDirection)
        assertEquals(View.LAYOUT_DIRECTION_LTR, en.resources.configuration.layoutDirection)
        assertEquals(View.LAYOUT_DIRECTION_RTL, ar.resources.configuration.layoutDirection)

        val enLabel = en.getString(R.string.process_text_ask_hermes)
        val zhLabel = zh.getString(R.string.process_text_ask_hermes)
        val arLabel = ar.getString(R.string.process_text_ask_hermes)
        assertEquals("Ask Hermes", enLabel)
        assertEquals("问 Hermes", zhLabel)
        assertEquals("اسأل Hermes", arLabel)

        for (locale in HermesLocale.explicitLocales) {
            val localized = ctx.forHermesLocale(locale)
            val label = localized.getString(R.string.process_text_ask_hermes)
            assertTrue("$locale process_text_ask_hermes blank", label.isNotBlank())
            assertTrue("$locale process_text_ask_hermes missing Hermes: $label", label.contains("Hermes"))
            if (locale != HermesLocale.EN) {
                assertNotEquals("$locale process_text_ask_hermes fell back to EN", enLabel, label)
            }
            if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                assertFalse(
                    "$locale process_text_ask_hermes leaked Han: $label",
                    label.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                )
            }
        }

        val info =
            ctx.packageManager.getActivityInfo(
                ComponentName(ctx, ProcessTextActivity::class.java),
                PackageManager.ComponentInfoFlags.of(0L),
            )
        assertEquals(R.string.process_text_ask_hermes, info.labelRes)
        assertNull(info.nonLocalizedLabel)
    }

    @Test
    fun arabicWorkspaceWidgetUnreadPluralsCoverAllSixCategories() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val arRes = ctx.forHermesLocale(HermesLocale.AR).resources

        val zero = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 0, 0)
        val one = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 1, 1)
        val two = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 2, 2)
        val three = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 3, 3)
        val eleven = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 11, 11)
        val hundred = arRes.getQuantityString(R.plurals.workspace_widget_messages_unread, 100, 100)

        assertEquals("الرسائل، لا توجد رسائل غير مقروءة", zero)
        assertEquals("الرسائل، رسالة واحدة غير مقروءة", one)
        assertEquals("الرسائل، رسالتان غير مقروءتين", two)
        assertTrue(
            (three.contains("3") || three.contains("٣")) &&
                three.contains("رسائل") &&
                three.contains("غير مقروءة"),
        )
        assertTrue(
            (eleven.contains("11") || eleven.contains("١١")) &&
                eleven.contains("رسالة") &&
                eleven.contains("غير مقروءة"),
        )
        assertTrue(
            (hundred.contains("100") || hundred.contains("١٠٠")) &&
                hundred.contains("رسالة") &&
                hundred.contains("غير مقروءة"),
        )
        assertEquals(6, setOf(zero, one, two, three, eleven, hundred).size)
    }

    @Test
    fun workspaceWidgetProviderHandlesLocaleChangedBroadcastCleanly() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = WorkspaceWidgetProvider()
        provider.onReceive(ctx, Intent(Intent.ACTION_LOCALE_CHANGED))
        provider.onReceive(ctx, null)

        val receivers =
            ctx.packageManager.queryBroadcastReceivers(
                Intent(Intent.ACTION_LOCALE_CHANGED).setPackage(ctx.packageName),
                PackageManager.ResolveInfoFlags.of(0L),
            )
        assertTrue(receivers.any { it.activityInfo.name == WorkspaceWidgetProvider::class.java.name })
    }

    @Test
    fun acceptLanguageHelpersResolveSafelyWithoutMutatingAppLocale() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertNull(defaultAcceptLanguageHeader(null))
        assertEquals("en", formatAcceptLanguageHeader(HermesLocale.EN))
        assertEquals("zh-CN,en;q=0.8", formatAcceptLanguageHeader(HermesLocale.ZH_CN))
        assertEquals("ar,en;q=0.8", formatAcceptLanguageHeader(HermesLocale.AR))
        val active = defaultAcceptLanguageHeader(ctx)
        assertEquals(AppLocaleManager(ctx).acceptLanguageHeader(), active)
        assertTrue(!active.isNullOrBlank() && (active == "en" || active.endsWith(",en;q=0.8")))
    }
}
