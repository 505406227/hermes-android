package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneAssistRefreshTest {
    @Test
    fun phoneAssistServiceActiveRevisionBumpsOnJvm() {
        val initial = PhoneAssistService.activeRevision
        PhoneAssistService.bumpActiveRevision()
        assertEquals(initial + 1, PhoneAssistService.activeRevision)
        PhoneAssistService.bumpActiveRevision()
        assertEquals(initial + 2, PhoneAssistService.activeRevision)
    }

    @Test
    fun observeAccessibilityServicesStateRechecksOnSubscribeAndUnregistersOnClose() {
        var registered = 0
        var unregistered = 0
        var notifications = 0
        var callback: (() -> Unit)? = null

        val handle =
            observeAccessibilityServicesState(
                registerListener = { onChanged ->
                    registered++
                    callback = onChanged
                    AutoCloseable { unregistered++ }
                },
                onStateChanged = { notifications++ },
            )

        assertEquals(1, registered)
        assertEquals(1, notifications)
        assertEquals(0, unregistered)

        callback?.invoke()
        callback?.invoke()
        assertEquals(3, notifications)

        handle.close()
        assertEquals(1, unregistered)
    }

    @Test
    fun observeAccessibilityServicesStateSkipsRecheckWhenManagerUnavailable() {
        var notifications = 0
        val handle =
            observeAccessibilityServicesState(
                registerListener = { null },
                onStateChanged = { notifications++ },
            )

        assertEquals(0, notifications)
        handle.close()
    }

    @Test
    fun switchStateTracksAccessibilityTransitionsAcrossGrantHealthStates() {
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            val activeOff =
                computePhoneControlSwitchState(
                    grantActive = true,
                    accessibilityEnabled = false,
                    returnedWithoutAccessibility = false,
                    grantHealth = PhoneControlGrantHealth.FullActive,
                    locale = locale,
                )
            val activeOn =
                computePhoneControlSwitchState(
                    grantActive = true,
                    accessibilityEnabled = true,
                    returnedWithoutAccessibility = false,
                    grantHealth = PhoneControlGrantHealth.FullActive,
                    locale = locale,
                )
            val activeOffAgain =
                computePhoneControlSwitchState(
                    grantActive = true,
                    accessibilityEnabled = false,
                    returnedWithoutAccessibility = false,
                    grantHealth = PhoneControlGrantHealth.FullActive,
                    locale = locale,
                )
            assertFalse(activeOff.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_NEED_ACCESS), activeOff.subtitle)
            assertTrue(activeOn.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_ACTIVE), activeOn.subtitle)
            assertFalse(activeOffAgain.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_NEED_ACCESS), activeOffAgain.subtitle)

            val declinedOff =
                computePhoneControlSwitchState(
                    grantActive = false,
                    accessibilityEnabled = false,
                    returnedWithoutAccessibility = true,
                    grantHealth = PhoneControlGrantHealth.Inactive,
                    locale = locale,
                )
            val declinedOn =
                computePhoneControlSwitchState(
                    grantActive = false,
                    accessibilityEnabled = true,
                    returnedWithoutAccessibility = true,
                    grantHealth = PhoneControlGrantHealth.Inactive,
                    locale = locale,
                )
            val clearedOff =
                computePhoneControlSwitchState(
                    grantActive = false,
                    accessibilityEnabled = false,
                    returnedWithoutAccessibility = false,
                    grantHealth = PhoneControlGrantHealth.Inactive,
                    locale = locale,
                )
            assertFalse(declinedOff.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_NEED_ACCESS), declinedOff.subtitle)
            assertFalse(declinedOn.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_OFF), declinedOn.subtitle)
            assertFalse(clearedOff.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_OFF), clearedOff.subtitle)

            val stoppedOff =
                computePhoneControlSwitchState(
                    grantActive = false,
                    accessibilityEnabled = false,
                    returnedWithoutAccessibility = false,
                    grantHealth = PhoneControlGrantHealth.StoppedByUser,
                    locale = locale,
                )
            val stoppedOn =
                computePhoneControlSwitchState(
                    grantActive = false,
                    accessibilityEnabled = true,
                    returnedWithoutAccessibility = false,
                    grantHealth = PhoneControlGrantHealth.StoppedByUser,
                    locale = locale,
                )
            assertFalse(stoppedOff.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_PAUSED), stoppedOff.subtitle)
            assertFalse(stoppedOn.checked)
            assertEquals(AppStrings.resolve(locale, AppStringKey.CONTROL_PAUSED), stoppedOn.subtitle)
        }
    }
}
