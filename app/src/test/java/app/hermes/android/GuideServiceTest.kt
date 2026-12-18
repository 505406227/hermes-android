package app.hermes.android

import org.junit.Assert.*
import org.junit.Test

class GuideServiceTest {
    private val all = GuideGrant(readAll = true, controls = setOf("notes"))

    @Test fun onlyAnExplicitGuideCanRunWithoutADeadline() {
        val policy = PhoneAssistPolicy(enabled = true, fill = false)
        assertEquals(MANUAL_ASSIST_DURATION_MS, policy.taskDuration(null))
        assertNull(policy.taskDuration(all))
        assertTrue(policy.permitsTask(null))
        assertFalse(policy.permitsTask("editor"))
        assertFalse(policy.copy(read = false).permitsTask(null))
    }

    @Test fun generalReadingDoesNotGrantGeneralActionsOrTyping() {
        assertTrue(all.canRead("weather"))
        for (step in PhoneStep.entries) assertFalse(all.allowsStep("weather", step))
        assertTrue(all.allowsStep("notes", PhoneStep.Open))
        assertTrue(all.allowsStep("notes", PhoneStep.Forward))
        assertTrue(all.allowsStep("notes", PhoneStep.Backward))
        for (step in listOf(PhoneStep.Focus, PhoneStep.Insert)) {
            assertFalse(all.allowsStep("notes", step))
            assertTrue(all.copy(fill = true).allowsStep("notes", step))
            assertFalse(all.copy(fill = true).allowsStep("weather", step))
            assertFalse(all.copy(readAll = false, apps = setOf("weather"), fill = true).allowsStep("notes", step))
        }
    }

    @Test fun aManualToggleCannotStartOrBlockAnExplicitPhoneGrant() {
        val old = PhoneAssistPolicy(enabled = false)
        assertFalse(old.permitsTask(null))
        assertNull(old.taskDuration(all))
        assertTrue(all.allowsStep("notes", PhoneStep.Open))
        assertFalse(GuideGrant(apps = setOf("notes"), controls = setOf("other")).valid)
        assertFalse(GuideGrant(readAll = true, fill = true).valid)
    }
}
