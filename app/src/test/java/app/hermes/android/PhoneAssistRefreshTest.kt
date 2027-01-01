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
        val activeOff =
            computePhoneControlSwitchState(
                grantActive = true,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = false,
                grantHealth = PhoneControlGrantHealth.FullActive,
            )
        val activeOn =
            computePhoneControlSwitchState(
                grantActive = true,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = PhoneControlGrantHealth.FullActive,
            )
        val activeOffAgain =
            computePhoneControlSwitchState(
                grantActive = true,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = false,
                grantHealth = PhoneControlGrantHealth.FullActive,
            )
        assertFalse(activeOff.checked)
        assertEquals(R.string.parity_control_need_access, activeOff.subtitleRes)
        assertTrue(activeOn.checked)
        assertEquals(R.string.parity_control_active, activeOn.subtitleRes)
        assertFalse(activeOffAgain.checked)
        assertEquals(R.string.parity_control_need_access, activeOffAgain.subtitleRes)

        val declinedOff =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = true,
                grantHealth = PhoneControlGrantHealth.Inactive,
            )
        val declinedOn =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = true,
                grantHealth = PhoneControlGrantHealth.Inactive,
            )
        val clearedOff =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = false,
                grantHealth = PhoneControlGrantHealth.Inactive,
            )
        assertFalse(declinedOff.checked)
        assertEquals(R.string.parity_control_need_access, declinedOff.subtitleRes)
        assertFalse(declinedOn.checked)
        assertEquals(R.string.parity_control_off, declinedOn.subtitleRes)
        assertFalse(clearedOff.checked)
        assertEquals(R.string.parity_control_off, clearedOff.subtitleRes)

        val stoppedOff =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = false,
                grantHealth = PhoneControlGrantHealth.StoppedByUser,
            )
        val stoppedOn =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = PhoneControlGrantHealth.StoppedByUser,
            )
        assertFalse(stoppedOff.checked)
        assertEquals(R.string.parity_control_paused, stoppedOff.subtitleRes)
        assertFalse(stoppedOn.checked)
        assertEquals(R.string.parity_control_paused, stoppedOn.subtitleRes)

        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            for (resId in listOf(
                activeOff.subtitleRes,
                activeOn.subtitleRes,
                declinedOn.subtitleRes,
                stoppedOff.subtitleRes,
            )) {
                val text = TestXmlResources.getString(locale, resId)
                assertTrue(text.isNotBlank())
                if (locale != HermesLocale.ZH_CN) {
                    assertFalse("$locale $resId leaked Han: $text", text.any { it in '一'..'龥' })
                }
            }
        }
    }
}
