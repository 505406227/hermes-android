package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Only the display row. No permission store, settings launch, registration or service. */
@RunWith(AndroidJUnit4::class)
class PhoneControlRowDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun restrictedGrantShowsItsReplacementAndTargetAtLargeFontInBothDirections() {
        val locale = mutableStateOf(HermesLocale.EN)
        val events = mutableListOf<Boolean>()
        ui.setContent {
            HermesTheme {
                val direction = if (locale.value == HermesLocale.AR) LayoutDirection.Rtl else LayoutDirection.Ltr
                val density = Density(LocalDensity.current.density, 1.5f)
                CompositionLocalProvider(
                    LocalHermesLocale provides locale.value,
                    LocalLayoutDirection provides direction,
                    LocalDensity provides density,
                ) {
                    Column(Modifier.widthIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                        PhoneControlSwitchBody(
                            switchState =
                                computePhoneControlSwitchState(
                                    false,
                                    true,
                                    false,
                                    PhoneControlGrantHealth.LegacyRestricted,
                                    activeScopedHint = true,
                                    locale = locale.value,
                                ),
                            bot = "writer",
                            canControl = true,
                            leadingIcon = HermesIcon.Pointer,
                            onToggle = { events.add(it) },
                        )
                    }
                }
            }
        }
        val toggle = ui.onNodeWithTag("inline-phone-control-switch")
        for (language in listOf(HermesLocale.EN, HermesLocale.AR, HermesLocale.ZH_CN)) {
            ui.runOnIdle { locale.value = language }
            toggle.assertIsOff()
            toggle.assert(hasStateDescription(AppStrings.resolve(language, AppStringKey.CONTROL_LIMITED_STATE)))
            toggle.assert(hasText(AppStrings.resolve(language, AppStringKey.CONTROL_LIMITED)))
            toggle.assert(hasText("writer", substring = true))
            for (part in listOf("status", "scope")) {
                val layouts = mutableListOf<TextLayoutResult>()
                ui
                    .onNodeWithTag("phone-control-$part", useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                val layout = layouts.single()
                assertTrue(layout.lineCount > 1)
                assertFalse(layout.hasVisualOverflow)
                assertFalse(layout.isLineEllipsized(layout.lineCount - 1))
            }
        }
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        toggle.performClick()
        ui.runOnIdle { assertEquals(listOf(true), events) }
    }

    @Test
    fun disablingTheRowRemovesThePreviousTargetAndKeepsOnlyOneToggleAction() {
        val authorized = mutableStateOf(true)
        val events = mutableListOf<Boolean>()
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalHermesLocale provides HermesLocale.EN) {
                    PhoneControlSwitchBody(
                        switchState = computePhoneControlSwitchState(true, true, false, locale = HermesLocale.EN),
                        bot = "writer",
                        canControl = authorized.value,
                        onToggle = { events.add(it) },
                    )
                }
            }
        }
        val toggle = ui.onNodeWithTag("inline-phone-control-switch")
        toggle.assertIsOn().assert(hasText("writer", substring = true)).performClick()
        ui.runOnIdle { authorized.value = false }
        toggle.assertIsNotEnabled().assertIsOff().assert(hasText("Sign in and select an assistant."))
        ui.onNodeWithTag("phone-control-scope", useUnmergedTree = true).assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(false), events) }
    }
}
