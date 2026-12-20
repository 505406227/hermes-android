package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ControlAvailabilityTest {
    @Test
    fun conflictingOwnersCannotConfirmASelection() {
        JSONObject().checkControlOwner("bot", "s1")
        val row = JSONObject().put("profile", "bot").put("session_id", "s1")
        row.checkControlOwner("bot", "s1")
        assertThrows(ApiException::class.java) { row.checkControlOwner("other", "s1") }
        assertThrows(ApiException::class.java) { row.checkControlOwner("bot", "s2") }
        assertThrows(ApiException::class.java) { row.checkControlOwner("bot", null) }
        row.put("session_id", JSONObject.NULL).checkControlOwner("bot", null)
    }

    @Test
    fun denialIsNotMistakenForAnOlderServerOrALostConnection() {
        assertEquals(ControlIssue.Denied, ApiException("refused", 403).controlIssue())
        assertEquals(
            ControlIssue.Denied,
            NativeGatewayRpcException(4003, "permission_denied").controlIssue(),
        )
        assertEquals(ControlIssue.Unsupported, NativeGatewayRpcException(-32601, "").controlIssue())
        assertEquals(
            ControlIssue.Offline,
            CachedProbeResult.TransientFailure(IOException()).controlIssue(),
        )
        assertEquals(
            ControlIssue.Unknown,
            ApiException("busy", 429, retryable = true).controlIssue(),
        )
        assertEquals(
            ControlIssue.Missing,
            CachedProbeResult.ResourceUnavailable("no session").controlIssue(),
        )
        assertNull(CachedProbeResult.Available("confirmed").controlIssue())
    }

    @Test
    fun aVerifiedLocalServiceWorksEvenWithoutInternetAndHasItsOwnReadback() {
        val known = NativeChatContract.SessionAuthority
        val optionalProbe = ProfileCapabilitySnapshot(runtimeIssue = ControlIssue.Unsupported)
        assertNull(privateControlIssue(true, false, true, known, optionalProbe, false))
        assertEquals(
            ControlIssue.Denied,
            privateControlIssue(false, true, false, known, optionalProbe, false),
        )
        assertEquals(
            ControlIssue.Offline,
            privateControlIssue(false, false, false, known, null, false),
        )
        assertEquals(
            ControlIssue.Unknown,
            privateControlIssue(false, false, false, known, null, true),
        )
        assertEquals(
            ControlIssue.Unsupported,
            privateControlIssue(true, false, true, NativeChatContract.PlainDesktop, null, true),
        )
        assertEquals(
            ControlIssue.Checking,
            privateControlIssue(true, false, true, null, null, true),
        )
    }

    @Test
    fun aStaleMenuCantMakeChangesWhileAChoiceIsUnavailable() {
        val state =
            SessionParameterState(
                canSwitchModel = true,
                canSwitchReasoning = true,
                supportedReasoningEfforts = listOf("low"),
                canToggleFast = true,
            )

        fun choices(parameters: SessionParameterState) =
            SessionChoiceControls(
                parameters,
                SessionMenu.Models,
                null,
                null,
                false,
                {},
                {},
                { _, _ -> },
                {},
            )
        val denied = state.withRestrictions(ControlIssue.Denied, null)
        assertTrue(denied.visible)
        assertFalse(choices(denied).canShow(SessionMenu.Models))
        assertFalse(choices(denied).accepts(SessionMenu.Reasoning))
        assertFalse(denied.canToggleFast)
        val oldCatalog = state.withRestrictions(null, ControlIssue.Checking)
        assertFalse(choices(oldCatalog).accepts(SessionMenu.Models))
        assertFalse(oldCatalog.allowsEffort("low"))
        assertTrue(oldCatalog.canToggleFast)
        val resolved = state.withRestrictions(null, null)
        assertTrue(choices(resolved).accepts(SessionMenu.Models))
        assertTrue(choices(resolved).accepts(SessionMenu.Reasoning))
        assertFalse(resolved.allowsEffort("persistent"))
    }

    @Test
    fun oneUnavailableActionDoesNotDisableTheOtherControls() {
        val state =
            SessionParameterState(
                canSwitchModel = true,
                canSwitchReasoning = true,
                fastIssue = ControlIssue.Unsupported,
            ).withRestrictions(null, null)
        assertTrue(state.canSwitchModel)
        assertNull(state.modelIssue)
        assertFalse(state.canSwitchReasoning)
        assertEquals(ControlIssue.Model, state.reasoningIssue)
        assertEquals(ControlIssue.Unsupported, state.fastIssue)
    }
}
