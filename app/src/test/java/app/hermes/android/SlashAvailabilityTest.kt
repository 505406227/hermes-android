package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashAvailabilityTest {
    private val available =
        buildSlashCommandCapabilities(
            true,
            false,
            true,
            true,
            false,
            SessionParameterState(visible = true, canSwitchModel = true, canToggleFast = true),
            supportedWorkflowCommands = setOf("goal", "refine", "shell"),
            canBackground = true,
        )

    @Test
    fun oldServicesShowTheSamePublicControlsButCannotActOnThem() {
        val legacy = buildSlashCommandCapabilities(true, false, false, true, false, null)
        for (input in listOf("/fast", "/model", "/goal", "/bg", "/btw", "/undo", "/refine")) {
            val visible = filterSlashCommands(input, legacy).first { it.command == input }
            assertEquals(ControlIssue.Unsupported, visible.issue)
            assertEquals(visible, typedSlashCommand("  $input  argument", legacy))
            assertFalse(visible in availableSlashCommands(legacy))
            assertNull(typedSlashCommand(input, available)?.issue)
        }
        assertNull(typedSlashCommand("/fast/report.txt", legacy))
        assertNull(typedSlashCommand("ask about /fast", legacy))
        assertNull(typedSlashCommand("/shell", available))
        assertTrue(filterSlashCommands("/shell", available).isEmpty())
        assertFalse(blockedCommandNotice("/shell arg").isNullOrEmpty())
    }

    @Test
    fun routeChangesOverrideCachedActionsWithoutDisablingLocalChatCreation() {
        for (reason in listOf(ControlIssue.Offline, ControlIssue.Denied, ControlIssue.Checking)) {
            val blocked = available.copy(routeIssue = reason)
            assertEquals(reason, typedSlashCommand("/GOAL continue 2", blocked)?.issue)
            assertEquals(reason, typedSlashCommand("/FAST", blocked)?.issue)
            assertEquals(listOf("/new"), availableSlashCommands(blocked).map { it.command })
        }
        assertNull(typedSlashCommand("/goal continue 2", available)?.issue)
    }

    @Test
    fun aNewChatCanSelectAModelWhileSessionOnlyControlsWait() {
        val fresh =
            buildSlashCommandCapabilities(
                true,
                false,
                true,
                false,
                false,
                SessionParameterState(visible = true, canSwitchModel = true),
            )
        assertNull(typedSlashCommand("/model", fresh)?.issue)
        assertEquals(ControlIssue.NewSession, typedSlashCommand("/compact", fresh)?.issue)
        assertEquals(ControlIssue.NewSession, typedSlashCommand("/fast", fresh)?.issue)
        val busy = available.copy(isRunning = true)
        assertNull(typedSlashCommand("/stop", busy)?.issue)
        assertNull(typedSlashCommand("/model", busy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/rewind", busy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/fast", busy)?.issue)
    }
}
