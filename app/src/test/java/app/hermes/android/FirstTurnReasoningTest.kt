package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstTurnReasoningTest {
    private val levels = listOf("none", "low", "high", "max")
    private val catalog = ModelCatalogSnapshot(
        providers = listOf("one", "two").map {
            DesensitizedModelProvider(
                it, it, listOf("a", "b"), efforts = mapOf("a" to levels, "b" to levels),
            )
        },
        currentProvider = "one",
        currentModel = "a",
        defaultReasoningEffort = "high",
    )
    private val caps = FirstTurnCapabilities(model = true, reasoning = true)

    @Test
    fun theEmptyComposerReflectsTheDefaultWithoutPinningItToTheFirstMessage() {
        val draft = ComposerQueue()
        val state = firstTurnParameters("alpha", caps, catalog, draft.firstTurn)
        assertEquals("one", state.provider)
        assertEquals("a", state.model)
        assertEquals("high", state.reasoningEffort)
        assertEquals(levels, state.supportedReasoningEfforts)
        assertTrue(state.canSwitchReasoning)
        assertNull(draft.firstTurn)
        assertFalse(JSONObject().apply { writeFirstTurn(draft.firstTurn) }.has("firstTurn"))
        val explicit = FirstTurnModel("alpha", "one", "a", "low")
        assertEquals("low", firstTurnParameters("alpha", caps, catalog, explicit).reasoningEffort)
        val refreshed = catalog.copy(defaultReasoningEffort = "none")
        assertEquals("low", firstTurnParameters("alpha", caps, refreshed, explicit).reasoningEffort)
        assertEquals("none", firstTurnParameters("alpha", caps, refreshed, null).reasoningEffort)
        assertEquals("low", JSONObject().apply { explicit.writeTo(this) }.getString("reasoning"))
    }

    @Test
    fun defaultsNeverCrossRoutesOrBecomeUnsupportedChoices() {
        fun forChoice(provider: String, model: String) =
            firstTurnParameters("alpha", caps, catalog, FirstTurnModel("alpha", provider, model))
        assertNull(forChoice("two", "a").reasoningEffort)
        assertNull(forChoice("one", "b").reasoningEffort)
        assertEquals("high", forChoice("ONE", "a").reasoningEffort)
        assertNull(firstTurnParameters("alpha", caps, catalog, FirstTurnModel("beta", "one", "a", "max")).reasoningEffort)
        for (level in listOf(null, "ultra", "invalid", "")) {
            val state = firstTurnParameters("alpha", caps, catalog.copy(defaultReasoningEffort = level), null)
            assertNull(state.reasoningEffort)
            assertEquals(levels, state.supportedReasoningEfforts)
        }
        val readOnly = firstTurnParameters("alpha", caps.copy(reasoning = false), catalog, null)
        assertFalse(readOnly.canSwitchReasoning)
        assertNull(readOnly.reasoningEffort)
        assertFalse(firstTurnParameters("alpha", FirstTurnCapabilities(), catalog, null).visible)
    }

    @Test
    fun theCurrentServiceResolvesCustomWithoutGuessingFromTheModelName() {
        fun service(
            name: String,
            current: Boolean,
            authenticated: Boolean = true,
            alias: String = "legacy-$name",
        ) = JSONObject(
            """{"slug":"$name","aliases":["$alias"],"is_current":$current,"authenticated":$authenticated,
                "models":["shared"],"capabilities":{"shared":{"reasoning":true}}}""",
        )

        fun state(provider: String, vararg rows: JSONObject): SessionParameterState {
            val raw = JSONObject().put("model", "shared").put("provider", provider).put("providers", org.json.JSONArray(rows.toList()))
            val catalog = projectDesensitizedModelCatalog(raw).copy(defaultReasoningEffort = "medium")
            return firstTurnParameters("alpha", caps, catalog, null)
        }
        val left = service("left", false)
        val right = service("right", true)
        val actual = state("custom", left, right)
        assertEquals("right", actual.provider)
        assertEquals("medium", actual.reasoningEffort)
        assertEquals("right", state("legacy-right", left, right).provider)
        assertEquals("left", state("LEFT", left, right).provider)
        assertNull(state("unknown", left, right).reasoningEffort)
        assertNull(state("custom", left, service("right", false)).reasoningEffort)
        assertNull(state("custom", service("left", true), right).reasoningEffort)
        assertNull(state("custom", service("custom", false, false), right).reasoningEffort)
        assertNull(state("legacy-right", service("left", false, alias = "legacy-right"), right).reasoningEffort)
        assertNull(state("custom", left, service("right", true, false)).reasoningEffort)
    }

    @Test
    fun theProfileCanReadOnlyItsOwnDefaultWithoutOpeningASession() {
        val scope = NativeWorkspaceAccess.Profile("alpha")
        val request = JSONObject().put("key", "reasoning")
        assertTrue(scope.allows("config.get", request))
        assertTrue(scope.allows("config.get", JSONObject().put("key", "approvals.mode")))
        assertFalse(scope.allows("config.get", JSONObject().put("key", "full")))
        assertFalse(scope.allows("config.get", JSONObject().put("key", "show_reasoning")))
        assertFalse(scope.allows("config.set", JSONObject().put("key", "reasoning").put("value", "low")))
        for (extra in listOf("session_id", "profile", "model", "value")) {
            assertFalse(scope.allows("config.get", JSONObject().put("key", "reasoning").put(extra, "beta")))
        }
        assertFalse(NativeWorkspaceAccess.Groups.allows("config.get", request))
        assertFalse(NativeWorkspaceAccess.InboxRead("alpha", "s").allows("config.get", request))
        val wire = nativeRoutedParams("config.get", request, "alpha")
        assertEquals(setOf("key", "profile"), wire.keys().asSequence().toSet())
        assertEquals("alpha", wire.getString("profile"))
    }
}
