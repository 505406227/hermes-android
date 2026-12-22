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

    @Test
    fun legacyAndUpstreamSlashCatalogResolveOfficialAliasesAndCommands() {
        // Legacy compatibility: aliases resolve straight to canonical SlashCommandId.
        assertEquals(SlashCommandId.Bg, typedSlashCommand("/background analyze logs", available)?.id)
        assertEquals(SlashCommandId.Compact, typedSlashCommand("/compress", available)?.id)
        assertEquals(SlashCommandId.Context, typedSlashCommand("/ctx", available)?.id)
        assertEquals(SlashCommandId.New, typedSlashCommand("/reset", available)?.id)
        assertTrue(filterSlashCommands("/background", available).any { it.id == SlashCommandId.Bg })

        val fullLegacy =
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
        val upstreamIdle = UpstreamSlashCapabilities(legacy = fullLegacy)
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
            val resolved = typedUpstreamSlashCommand(cmd, upstreamIdle)
            assertTrue("Expected $cmd to resolve", resolved != null)
            assertNull("Expected $cmd available while idle", resolved?.issue)
        }

        // Unsupported workflow commands on a partial server accurately report ControlIssue.Unsupported.
        val partialUpstream = UpstreamSlashCapabilities(legacy = available)
        assertEquals(ControlIssue.Unsupported, typedUpstreamSlashCommand("/loop", partialUpstream)?.issue)
        assertEquals(ControlIssue.Unsupported, typedUpstreamSlashCommand("/plan", partialUpstream)?.issue)

        // /learning and /memory-graph map to /journey (Section N Star Map).
        assertEquals(UpstreamSlashCommandId.Journey, typedUpstreamSlashCommand("/learning", upstreamIdle)?.id)
        assertEquals(UpstreamSlashCommandId.Journey, typedUpstreamSlashCommand("/memory-graph", upstreamIdle)?.id)
        assertTrue(filterUpstreamSlashCommands("/memory-graph", upstreamIdle).any { it.id == UpstreamSlashCommandId.Journey })

        // While idle, /steer & /stop have ControlIssue.Missing; while running, /steer & /stop unlock
        // and /retry, /branch, /moa, /plan, /refine are gated as ControlIssue.Busy per upstream #26.
        assertEquals(ControlIssue.Missing, typedUpstreamSlashCommand("/steer pivot", upstreamIdle)?.issue)
        val upstreamBusy = UpstreamSlashCapabilities(legacy = fullLegacy.copy(isRunning = true))
        assertNull(typedUpstreamSlashCommand("/steer pivot", upstreamBusy)?.issue)
        assertNull(typedUpstreamSlashCommand("/s pivot", upstreamBusy)?.issue)
        assertNull(typedUpstreamSlashCommand("/stop", upstreamBusy)?.issue)
        assertNull(typedUpstreamSlashCommand("/discard", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedUpstreamSlashCommand("/retry", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedUpstreamSlashCommand("/branch", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedUpstreamSlashCommand("/fork", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedUpstreamSlashCommand("/moa", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedUpstreamSlashCommand("/plan", upstreamBusy)?.issue)
        assertEquals(ControlIssue.Busy, typedUpstreamSlashCommand("/refine", upstreamBusy)?.issue)

        // Red-line host commands remain safely blocked.
        assertNull(typedUpstreamSlashCommand("/shell ls", upstreamIdle))
        assertTrue(filterUpstreamSlashCommands("/shell", upstreamIdle).isEmpty())
    }
}
