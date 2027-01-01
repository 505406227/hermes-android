package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import app.hermes.android.designsystem.HermesTheme
import org.junit.Rule
import org.junit.Test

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
                CompositionLocalProvider(
                    LocalHermesLocale provides locale.value,
                    LocalLayoutDirection provides if (locale.value.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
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
}
