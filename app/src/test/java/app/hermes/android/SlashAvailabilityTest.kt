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
            assertEquals(listOf("/new", "/timestamps", "/palette", "/help"), availableSlashCommands(blocked).map { it.command })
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

    @Test
    fun allSlashEntriesResolveOfficialAliasesAndCommands() {
        // Aliases resolve straight to canonical SlashCommandId.
        assertEquals(SlashCommandId.Bg, typedSlashCommand("/background analyze logs", available)?.id)
        assertEquals(SlashCommandId.Compact, typedSlashCommand("/compress", available)?.id)
        assertEquals(SlashCommandId.Context, typedSlashCommand("/ctx", available)?.id)
        assertEquals(SlashCommandId.New, typedSlashCommand("/reset", available)?.id)
        assertTrue(filterSlashCommands("/background", available).any { it.id == SlashCommandId.Bg })

        val full =
            buildSlashCommandCapabilities(
                isPrivateSession = true,
                isReadOnly = false,
                isSessionAuthority = true,
                hasSessionId = true,
                isStreaming = false,
                params = SessionParameterState(visible = true, canSwitchModel = true, canSwitchReasoning = true, canToggleFast = true),
                supportedWorkflowCommands = WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES,
                canBackground = true,
                canMoa = true,
            )
        val upstreamIdle = full.copy(canDiscardWaiting = true)
        val expectedIdleCommands =
            listOf(
                "/retry",
                "/discard",
                "/btw",
                "/background",
                "/bg",
                "/queue",
                "/q",
                "/goal",
                "/loop",
                "/moa",
                "/plan",
                "/refine",
                "/branch",
                "/fork",
                "/journey",
                "/learning",
                "/memory-graph",
                "/status",
                "/history",
                "/agents",
                "/tasks",
                "/reasoning",
                "/save",
                "/rollback",
                "/palette",
                "/help",
            )
        for (cmd in expectedIdleCommands) {
            val resolved = typedSlashCommand(cmd, upstreamIdle)
            assertTrue("Expected $cmd to resolve", resolved != null)
            assertNull("Expected $cmd available while idle", resolved?.issue)
        }

        // Unsupported workflow commands on a partial server accurately report ControlIssue.Unsupported.
        val partialUpstream = available
        assertEquals(ControlIssue.Unsupported, typedSlashCommand("/loop", partialUpstream)?.issue)
        assertEquals(ControlIssue.Unsupported, typedSlashCommand("/plan", partialUpstream)?.issue)

        // /learning and /memory-graph map to /journey (Section N Star Map).
        assertEquals(SlashCommandId.Journey, typedSlashCommand("/learning", upstreamIdle)?.id)
        assertEquals(SlashCommandId.Journey, typedSlashCommand("/memory-graph", upstreamIdle)?.id)
        assertTrue(filterSlashCommands("/memory-graph", upstreamIdle).any { it.id == SlashCommandId.Journey })

        // While idle, /steer & /stop have ControlIssue.Missing; while running, /steer & /stop unlock
        // and /retry, /branch, /moa, /plan, /refine are gated as ControlIssue.Busy per upstream #26.
        assertEquals(ControlIssue.Missing, typedSlashCommand("/steer pivot", upstreamIdle)?.issue)
        val upstreamBusy = upstreamIdle.copy(isRunning = true)
        assertNull(typedSlashCommand("/steer pivot", upstreamBusy)?.issue)
        assertNull(typedSlashCommand("/s pivot", upstreamBusy)?.issue)
        assertNull(typedSlashCommand("/stop", upstreamBusy)?.issue)
        assertNull(typedSlashCommand("/discard", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/retry", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/branch", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/fork", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/moa", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/plan", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedSlashCommand("/refine", upstreamBusy)?.issue)

        // Red-line host commands remain safely blocked.
        assertNull(typedSlashCommand("/shell ls", upstreamIdle))
        assertTrue(filterSlashCommands("/shell", upstreamIdle).isEmpty())
    }
}
