package app.hermes.android

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.Locale

class MobileGrantPolicyLocaleDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val baseWallMs = 1_775_000_000_000L

    private fun syntheticSubject() =
        MobileGrantSubject(
            serverOrigin = "https://synth-locale.invalid",
            accountIdentity = "acct-locale-01",
            deviceId = "dev-locale-01",
            botProfile = "default",
        )

    @Test
    fun englishAndArabicRenderLocalizedOverviewAndCalendarGrantSheet() {
        val locale = mutableStateOf(HermesLocale.EN)
        val subject = syntheticSubject()
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        val calendar =
            MobileCalendarInfo(
                id = "1",
                providerId = 1L,
                title = "Work",
                accountName = "local",
                accountType = "LOCAL",
                writable = true,
                primary = true,
            )

        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        MobileGrantPolicyOverview(
                            subject = subject,
                            store = store,
                            coordinator = coordinator,
                            calendarInfos = listOf(calendar),
                            nowWallMs = { baseWallMs },
                            osPermissionSnapshotOverride =
                                MobileGrantOsPermissionSnapshot(
                                    calendarReadGranted = true,
                                    calendarWriteGranted = true,
                                ),
                        )
                    }
                }
            }
        }

        // English overview and Calendar sheet
        ui.onNodeWithText("Available capabilities").assertIsDisplayed()
        ui.onNodeWithText("Calendar").performScrollTo().performClick()
        ui.onNodeWithText("Configure Calendar").assertIsDisplayed()
        ui.onNodeWithText("Duration").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Confirmation").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Allowed actions").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Scope").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("System permissions").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Calendar read permission").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Save permission").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()

        // Switch live to Arabic RTL and reopen Calendar sheet
        ui.runOnIdle { locale.value = HermesLocale.AR }
        ui.onNodeWithText("الصلاحيات المتاحة").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("التقويم").performScrollTo().performClick()
        ui.onNodeWithText("إعداد صلاحية التقويم").assertIsDisplayed()
        ui.onNodeWithText("المدة").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("التأكيد").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("الإجراءات المسموح بها").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("النطاق").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("أذونات النظام").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("إذن قراءة التقويم").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("حفظ الإذن").assertIsDisplayed()
    }

    @Test
    fun englishAndArabicRenderLocalizedContactsAndLocationPermissionCards() {
        val locale = mutableStateOf(HermesLocale.EN)
        val subject = syntheticSubject()
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }

        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        MobileGrantPolicyOverview(
                            subject = subject,
                            store = store,
                            coordinator = coordinator,
                            nowWallMs = { baseWallMs },
                            osPermissionSnapshotOverride =
                                MobileGrantOsPermissionSnapshot(
                                    contactsReadGranted = false,
                                    locationServiceEnabled = false,
                                    locationCoarseGranted = false,
                                    locationFineGranted = false,
                                ),
                        )
                    }
                }
            }
        }

        // English Contacts & Location permission cards
        ui.onNodeWithText("Contacts").performScrollTo().performClick()
        ui.onNodeWithText("Contacts read permission").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Request contacts access").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()

        ui.onNodeWithText("Location").performScrollTo().performClick()
        ui.onNodeWithText("Device location switch").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Location is off").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Open Location settings").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Approximate location (while in use)").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()

        // Switch live to Arabic RTL and verify Contacts & Location permission cards
        ui.runOnIdle { locale.value = HermesLocale.AR }
        ui.onNodeWithText("جهات الاتصال").performScrollTo().performClick()
        ui.onNodeWithText("إذن قراءة جهات الاتصال").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("طلب الوصول لجهات الاتصال").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("إلغاء").performClick()

        ui.onNodeWithText("الموقع").performScrollTo().performClick()
        ui.onNodeWithText("مفتاح موقع الجهاز").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("الموقع متوقف").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("فتح إعدادات الموقع").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("موقع تقريبي (أثناء الاستخدام)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun germanWithChineseOsSecondaryFallsBackToEnglishNotChinese() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val zhHansCn = Locale.forLanguageTag("zh-Hans-CN")
        val multiConfig =
            Configuration(base.resources.configuration).apply {
                setLocales(LocaleList(Locale.GERMAN, zhHansCn))
            }
        val multiLocaleContext = base.createConfigurationContext(multiConfig)
        assertEquals(
            2,
            multiLocaleContext.resources.configuration.locales
                .size(),
        )
        assertEquals(
            "已归档 · 只读",
            multiLocaleContext.forHermesLocale(HermesLocale.ZH_CN).getString(R.string.composer_archived),
        )
        val pinnedContext = multiLocaleContext.forHermesLocale(HermesLocale.DE)
        assertEquals(
            1,
            pinnedContext.resources.configuration.locales
                .size(),
        )
        assertEquals(
            "de",
            pinnedContext.resources.configuration.locales[0]
                .language,
        )
        assertEquals("Transkribieren", pinnedContext.getString(R.string.composer_transcribe))
        assertEquals("Archiviert · Schreibgeschützt", pinnedContext.getString(R.string.composer_archived))

        var composeLocaleCount = -1
        var composeLocaleLang = ""
        ui.setContent {
            CompositionLocalProvider(LocalContext provides multiLocaleContext) {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.DE) {
                    val pinnedRes = LocalResources.current
                    composeLocaleCount =
                        pinnedRes.configuration.locales
                            .size()
                    composeLocaleLang =
                        pinnedRes.configuration.locales[0]
                            .language
                    HermesTheme {
                        Column {
                            Text(stringResource(R.string.composer_transcribe))
                            Text(stringResource(R.string.composer_archived))
                        }
                    }
                }
            }
        }
        ui.onNodeWithText("Transkribieren").assertIsDisplayed()
        ui.onNodeWithText("Archiviert · Schreibgeschützt").assertIsDisplayed()
        ui.onNodeWithText("已归档 · 只读").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(1, composeLocaleCount)
            assertEquals("de", composeLocaleLang)
        }
    }

    @Test
    fun missingGermanTranslationWithChineseOsSecondaryFallsBackToEnglish() {
        val testBase = InstrumentationRegistry.getInstrumentation().context
        val zhHansCn = Locale.forLanguageTag("zh-Hans-CN")
        val multiConfig =
            Configuration(testBase.resources.configuration).apply {
                setLocales(LocaleList(Locale.GERMAN, zhHansCn))
            }
        val multiLocaleTestContext = testBase.createConfigurationContext(multiConfig)
        val probeId = app.hermes.android.test.R.string.test_locale_fallback_probe
        assertEquals(
            2,
            multiLocaleTestContext.resources.configuration.locales
                .size(),
        )
        // Confirm the test APK carries both the default English fallback and the Chinese probe string.
        assertEquals(
            "中文次选不应命中",
            multiLocaleTestContext.forHermesLocale(HermesLocale.ZH_CN).getString(probeId),
        )
        val pinnedDe = multiLocaleTestContext.forHermesLocale(HermesLocale.DE)
        assertEquals(
            1,
            pinnedDe.resources.configuration.locales
                .size(),
        )
        assertEquals(
            "de",
            pinnedDe.resources.configuration.locales[0]
                .language,
        )
        assertEquals("English fallback probe", pinnedDe.getString(probeId))

        var composeLocaleCount = -1
        var composeLocaleLang = ""
        ui.setContent {
            CompositionLocalProvider(LocalContext provides multiLocaleTestContext) {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.DE) {
                    val pinnedRes = LocalResources.current
                    composeLocaleCount =
                        pinnedRes.configuration.locales
                            .size()
                    composeLocaleLang =
                        pinnedRes.configuration.locales[0]
                            .language
                    Text(stringResource(probeId))
                }
            }
        }
        ui.onNodeWithText("English fallback probe").assertIsDisplayed()
        ui.onNodeWithText("中文次选不应命中").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(1, composeLocaleCount)
            assertEquals("de", composeLocaleLang)
        }
    }
}
