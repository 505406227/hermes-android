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

    @Test
    fun idleUnknownCatalogFailureIsTerminalInFirstTurnAndExistingChat() {
        val idleUnknownCatalog =
            resolveChoiceAvailability(
                routeIssue = null,
                routeLoading = false,
                hasCatalog = false,
                rawCatalogIssue = ControlIssue.Unknown,
                catalogLoading = false,
            )
        assertNull(idleUnknownCatalog.realRouteIssue)
        assertEquals(ControlIssue.Unknown, idleUnknownCatalog.realCatalogIssue)
        assertTrue(idleUnknownCatalog.routeProbing)
        assertFalse(idleUnknownCatalog.catalogProbing)
        assertFalse(resolveFirstTurnHydrating(idleUnknownCatalog, hasSummary = false, hasCatalog = false))
        assertFalse(resolveFirstTurnHydrating(idleUnknownCatalog, hasSummary = true, hasCatalog = false))
        assertFalse(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = false, idleUnknownCatalog))
        val restricted = SessionParameterState().withRestrictions(idleUnknownCatalog.realRouteIssue, idleUnknownCatalog.realCatalogIssue)
        assertEquals(ControlIssue.Unknown, restricted.modelIssue)
        assertEquals(ControlIssue.Unknown, restricted.reasoningIssue)
        assertFalse(restricted.canSwitchModel)

        val cachedWithFailedRefresh =
            resolveChoiceAvailability(
                routeIssue = null,
                routeLoading = false,
                hasCatalog = true,
                rawCatalogIssue = ControlIssue.Unknown,
                catalogLoading = false,
            )
        assertEquals(ControlIssue.Unknown, cachedWithFailedRefresh.realCatalogIssue)
        assertFalse(cachedWithFailedRefresh.catalogProbing)
        assertFalse(resolveFirstTurnHydrating(cachedWithFailedRefresh, hasSummary = false, hasCatalog = true))
        assertFalse(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = true, cachedWithFailedRefresh))
    }

    @Test
    fun idleUnknownRouteFailureIsTerminalWithoutActiveProbe() {
        val idleUnknownRoute =
            resolveChoiceAvailability(
                routeIssue = ControlIssue.Unknown,
                routeLoading = false,
                hasCatalog = false,
                rawCatalogIssue = null,
                catalogLoading = false,
            )
        assertEquals(ControlIssue.Unknown, idleUnknownRoute.realRouteIssue)
        assertNull(idleUnknownRoute.realCatalogIssue)
        assertFalse(idleUnknownRoute.routeProbing)
        assertTrue(idleUnknownRoute.catalogProbing)
        assertFalse(resolveFirstTurnHydrating(idleUnknownRoute, hasSummary = false, hasCatalog = false))
        assertFalse(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = false, idleUnknownRoute))

        val loadingUnknownRoute =
            resolveChoiceAvailability(
                routeIssue = ControlIssue.Unknown,
                routeLoading = true,
                hasCatalog = false,
                rawCatalogIssue = null,
                catalogLoading = false,
            )
        assertNull(loadingUnknownRoute.realRouteIssue)
        assertTrue(loadingUnknownRoute.routeProbing)
        assertTrue(resolveFirstTurnHydrating(loadingUnknownRoute, hasSummary = false, hasCatalog = false))
        assertTrue(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = false, loadingUnknownRoute))
    }

    @Test
    fun activeCatalogLoadAndCheckingRemainHydratingUntilResolved() {
        val loadingUnknownCatalog =
            resolveChoiceAvailability(
                routeIssue = null,
                routeLoading = false,
                hasCatalog = false,
                rawCatalogIssue = ControlIssue.Unknown,
                catalogLoading = true,
            )
        assertNull(loadingUnknownCatalog.realCatalogIssue)
        assertTrue(loadingUnknownCatalog.catalogProbing)
        assertTrue(resolveFirstTurnHydrating(loadingUnknownCatalog, hasSummary = true, hasCatalog = false))
        assertTrue(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = false, loadingUnknownCatalog))
        assertFalse(resolveExistingChatHydrating(hasKnownParams = true, hasCatalog = false, loadingUnknownCatalog))

        val initialChecking =
            resolveChoiceAvailability(
                routeIssue = ControlIssue.Checking,
                routeLoading = false,
                hasCatalog = false,
                rawCatalogIssue = ControlIssue.Checking,
                catalogLoading = false,
            )
        assertNull(initialChecking.realRouteIssue)
        assertNull(initialChecking.realCatalogIssue)
        assertTrue(initialChecking.routeProbing)
        assertTrue(initialChecking.catalogProbing)
        assertTrue(resolveFirstTurnHydrating(initialChecking, hasSummary = false, hasCatalog = false))
        assertTrue(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = false, initialChecking))

        val cachedLoadingUnknown =
            resolveChoiceAvailability(
                routeIssue = null,
                routeLoading = false,
                hasCatalog = true,
                rawCatalogIssue = ControlIssue.Unknown,
                catalogLoading = true,
            )
        assertNull(cachedLoadingUnknown.realCatalogIssue)
        assertFalse(cachedLoadingUnknown.catalogProbing)
        assertFalse(resolveFirstTurnHydrating(cachedLoadingUnknown, hasSummary = false, hasCatalog = true))
        assertFalse(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = true, cachedLoadingUnknown))
    }

    @Test
    fun mixedTerminalAndProbingStatesDoNotKeepHydrating() {
        val idleUnknownRouteLoadingCatalog =
            resolveChoiceAvailability(
                routeIssue = ControlIssue.Unknown,
                routeLoading = false,
                hasCatalog = false,
                rawCatalogIssue = ControlIssue.Unknown,
                catalogLoading = true,
            )
        assertEquals(ControlIssue.Unknown, idleUnknownRouteLoadingCatalog.realRouteIssue)
        assertNull(idleUnknownRouteLoadingCatalog.realCatalogIssue)
        assertFalse(idleUnknownRouteLoadingCatalog.routeProbing)
        assertTrue(idleUnknownRouteLoadingCatalog.catalogProbing)
        assertFalse(resolveFirstTurnHydrating(idleUnknownRouteLoadingCatalog, hasSummary = false, hasCatalog = false))
        assertFalse(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = false, idleUnknownRouteLoadingCatalog))

        val checkingRouteIdleUnknownCatalog =
            resolveChoiceAvailability(
                routeIssue = ControlIssue.Checking,
                routeLoading = false,
                hasCatalog = false,
                rawCatalogIssue = ControlIssue.Unknown,
                catalogLoading = false,
            )
        assertNull(checkingRouteIdleUnknownCatalog.realRouteIssue)
        assertEquals(ControlIssue.Unknown, checkingRouteIdleUnknownCatalog.realCatalogIssue)
        assertTrue(checkingRouteIdleUnknownCatalog.routeProbing)
        assertFalse(checkingRouteIdleUnknownCatalog.catalogProbing)
        assertFalse(resolveFirstTurnHydrating(checkingRouteIdleUnknownCatalog, hasSummary = false, hasCatalog = false))
        assertFalse(resolveExistingChatHydrating(hasKnownParams = false, hasCatalog = false, checkingRouteIdleUnknownCatalog))
    }

    @Test
    fun unverifiedDirectoryProbesOnlyUntilItFailsOrVerifies() {
        assertTrue(
            isDirectoryProbing(
                directoryVerified = false,
                directoryDenied = false,
                directoryError = "",
                directoryLoading = false,
                online = true,
            ),
        )
        assertTrue(
            isDirectoryProbing(
                directoryVerified = false,
                directoryDenied = false,
                directoryError = "暂时无法连接",
                directoryLoading = true,
                online = true,
            ),
        )
        assertFalse(
            isDirectoryProbing(
                directoryVerified = false,
                directoryDenied = false,
                directoryError = "暂时无法连接",
                directoryLoading = false,
                online = true,
            ),
        )
        assertFalse(
            isDirectoryProbing(
                directoryVerified = false,
                directoryDenied = false,
                directoryError = "",
                directoryLoading = false,
                online = false,
            ),
        )
        assertFalse(
            isDirectoryProbing(
                directoryVerified = false,
                directoryDenied = true,
                directoryError = "",
                directoryLoading = true,
                online = true,
            ),
        )
        assertFalse(
            isDirectoryProbing(
                directoryVerified = true,
                directoryDenied = false,
                directoryError = "",
                directoryLoading = false,
                online = true,
            ),
        )
    }

    @Test
    fun activeParameterStateAndContextSummaryRespectAuthorityAndDenialGuards() {
        val session =
            SessionState("s1").apply {
                botProfile = "alpha"
                sessionId = "sid-1"
            }
        val clearAvailability =
            ChoiceAvailability(
                realRouteIssue = null,
                realCatalogIssue = null,
                routeProbing = false,
                catalogProbing = false,
            )
        val optimistic =
            LastKnownModelSnapshot(
                provider = "prov",
                model = "m-fast",
                reasoningEffort = "low",
                supportedEfforts = listOf("low", "high"),
            )
        val catalog = ModelCatalogSnapshot(providers = emptyList(), currentProvider = "prov", currentModel = "m-fast")
        val known =
            SessionParameterState(
                provider = "prov",
                model = "m-fast",
                canSwitchModel = true,
                canSwitchReasoning = true,
                supportedReasoningEfforts = listOf("low"),
            )

        assertNull(
            resolveActiveSessionParameterState(
                inGroupRoom = true,
                showVerifiedHistory = true,
                activeChatProfile = "alpha",
                session = session,
                sessionDenied = false,
                isPrivateAuthority = true,
                knownParams = known,
                readableCatalog = catalog,
                lastKnownModel = optimistic,
                availability = clearAvailability,
            ),
        )
        assertNull(
            resolveActiveSessionParameterState(
                inGroupRoom = false,
                showVerifiedHistory = true,
                activeChatProfile = "alpha",
                session = session,
                sessionDenied = true,
                isPrivateAuthority = true,
                knownParams = known,
                readableCatalog = catalog,
                lastKnownModel = optimistic,
                availability = clearAvailability,
            ),
        )

        val optimisticState =
            resolveActiveSessionParameterState(
                inGroupRoom = false,
                showVerifiedHistory = true,
                activeChatProfile = "alpha",
                session = session,
                sessionDenied = false,
                isPrivateAuthority = false,
                knownParams = known,
                readableCatalog = null,
                lastKnownModel = optimistic,
                availability = clearAvailability,
            )
        assertEquals("m-fast", optimisticState?.model)
        assertFalse(optimisticState?.canSwitchModel ?: true)
        assertFalse(optimisticState?.canSwitchReasoning ?: true)

        val summary = SessionContextSummary(usedTokens = 100L, maxTokens = 1000L, percent = 10, model = "m-fast")
        assertNull(resolveActiveContextSummary(false, summary, optimisticState))
        assertEquals(summary, resolveActiveContextSummary(true, summary, optimisticState))
        assertNull(
            resolveActiveContextSummary(
                true,
                summary.copy(model = "other-model"),
                optimisticState,
            ),
        )
    }
}
