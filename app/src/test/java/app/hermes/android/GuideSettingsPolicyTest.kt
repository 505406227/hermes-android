package app.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideSettingsPolicyTest {
    @Test fun disabledAccountsDoNotReactivateOtherPermissions() {
        val disabled = PhoneAssistPolicy(enabled = false, read = true, fill = true, shortcut = true)
        val read = disabled.withPageRead(true)
        assertTrue(read.canRead)
        assertFalse(read.canFill)
        assertFalse(read.canUseShortcut)
        val fill = disabled.withManualFill(true)
        assertTrue(fill.canFill)
        assertFalse(fill.canRead)
        assertFalse(fill.canUseShortcut)
    }

    @Test fun revokingOnePermissionKeepsTheOtherAndDisablesUnusedShortcuts() {
        val both = PhoneAssistPolicy(enabled = true, read = true, fill = true, shortcut = true)
        val noFill = both.withManualFill(false)
        assertTrue(noFill.canRead)
        assertTrue(noFill.canUseShortcut)
        val noRead = both.withPageRead(false)
        assertTrue(noRead.canFill)
        assertFalse(noRead.canRead)
        assertFalse(noRead.withPageRead(true).canUseShortcut)
        assertFalse(noRead.withManualFill(false).enabled)
    }
}
