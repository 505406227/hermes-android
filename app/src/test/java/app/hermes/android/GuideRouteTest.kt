package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class GuideRouteTest {
    private val chosen = FirstTurnModel("helper", "custom:phone", "fast", "high")
    private val provider = DesensitizedModelProvider(
        chosen.provider, "Phone", listOf("fast", "slow"), efforts = mapOf("fast" to listOf("low", "high")),
    )
    private val catalog = ModelCatalogSnapshot(listOf(provider), chosen.provider, chosen.model, "high")
    private val caps = FirstTurnCapabilities(model = true, reasoning = true)

    @Test fun deletedBotCorruptChoiceAndCrossBotChoiceMustNotFallBack() {
        assertFalse(guideSelectionValid("helper", chosen, listOf("other")))
        assertFalse(guideSelectionValid("other", chosen, listOf("other")))
        assertFalse(guideSelectionValid("helper", readGuideModel("helper", "bad"), listOf("helper")))
        assertFalse(guideSelectionValid("", null, null))
        assertTrue(guideSelectionValid("helper", chosen, listOf("helper")))
        assertTrue(guideSelectionValid("helper", null, listOf("helper")))
    }

    @Test fun followUsesTheActiveAccountModelAndHonorsItsSupportedEffort() {
        assertEquals(chosen, defaultGuideModel("helper", caps, catalog))
        assertNull(defaultGuideModel("helper", caps, catalog.copy(currentProvider = "")))
        assertNull(defaultGuideModel("helper", caps, catalog.copy(currentModel = "unknown")))
        assertNull(defaultGuideModel("helper", caps.copy(model = false), catalog))
        assertNull(defaultGuideModel("helper", caps.copy(reasoning = false), catalog)?.effort)
    }

    @Test fun changingEffortToDefaultKeepsPinnedModelEvenIfCurrentBotUsesTheSameOne() {
        val state = guideParameters("helper", caps, catalog, chosen, direct = true)
        val reset = guideEffortChoice(chosen, "helper", state, null)
        assertEquals(chosen.copy(effort = null), reset)
        assertNull(guideParameters("helper", caps, catalog, reset, direct = true).reasoningEffort)
        assertEquals("fast", guideParameters("helper", caps, catalog.copy(currentModel = "slow"), reset, direct = true).model)
        assertEquals("high", guideParameters("helper", caps, catalog, null, direct = true).reasoningEffort)
        assertNull(guideEffortChoice(null, "helper", state, null))
        assertEquals(chosen.copy(effort = "low"), guideEffortChoice(null, "helper", state, "low"))
    }

    @Test fun unsupportedSelectionsAreExcludedRatherThanClosingTheSheetSilently() {
        val providers = listOf(
            provider.copy(models = listOf("fast", "", "http://invalid", " fast ")),
            provider.copy(slug = "invalid slug"),
            provider.copy(slug = "inactive", authenticated = false),
        )
        val offered = catalog.copy(providers = providers).guideProviders("helper")
        assertEquals(listOf(provider.copy(models = listOf("fast"))), offered)
    }

    @Test fun unknownLocalCustomRoutesAndUnsupportedEffortsDoNotSwitchToAnotherAccount() {
        assertFalse(guideRouteAvailable(chosen, local = true, direct = false))
        assertFalse(guideRouteAvailable(chosen.copy(effort = null), local = true, direct = false))
        assertFalse(guideRouteAvailable(chosen, local = false, direct = false))
        assertTrue(guideRouteAvailable(chosen.copy(effort = null), local = false, direct = false))
        assertTrue(guideRouteAvailable(chosen, local = true, direct = true))
        assertTrue(guideRouteAvailable(null, local = true, direct = false))
    }

    @Test fun transportAndAuthorizationRemainDistinctFromInvalidSelections() = runBlocking {
        for (code in listOf(0, 401, 403, 429, 503)) {
            val failed = ApiException("test", httpCode = code)
            val error = runCatching {
                chosen.checkGuideSelection("helper", NativeChatContract.SessionAuthority) { _, _ -> throw failed }
            }.exceptionOrNull()
            assertSame(failed, error)
        }
        val unsupported = runCatching {
            chosen.checkGuideSelection("helper", NativeChatContract.SessionAuthority) { _, _ -> JSONObject() }
        }.exceptionOrNull()
        assertTrue(unsupported is FirstTurnMismatch)
    }
}
