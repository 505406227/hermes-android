package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstTurnReasoningTest {
    @Test
    fun reasoningLabelsCoverTheWholeSessionRangeAndDistinguishMediumFromRunning() {
        val labels =
            mapOf(
                "none" to "关",
                "minimal" to "极低",
                "low" to "低",
                "medium" to "中等",
                "high" to "高",
                "xhigh" to "极高",
                "max" to "最大",
                "ultra" to "超强",
                "persistent" to "持久",
            )
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertEquals(sessionReasoningEfforts, labels.keys)
        for ((effort, label) in labels) assertEquals(label, reasoningEffortLabel(effort, zhRes, HermesLocale.ZH_CN))
        assertEquals("关", reasoningEffortLabel("off", zhRes, HermesLocale.ZH_CN))
        assertEquals("中等", reasoningEffortLabel(" MEDIUM ", zhRes, HermesLocale.ZH_CN))
        assertEquals("custom", reasoningEffortLabel("custom", zhRes, HermesLocale.ZH_CN))
    }

    private val levels = listOf("none", "low", "high", "max")
    private val catalog =
        ModelCatalogSnapshot(
            providers =
                listOf("one", "two").map {
                    DesensitizedModelProvider(
                        it,
                        it,
                        listOf("a", "b"),
                        efforts = mapOf("a" to levels, "b" to levels),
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
    fun onlyAnExplicitCapabilityOnThisRouteCanOfferPersistentReasoning() {
        val models = listOf("a", "b")
        val remote = JSONObject().put("reasoning", true).put("persistent_reasoning", true)
        val legacy = JSONObject().put("reasoning", true)
        val provider = JSONObject().put("capabilities", JSONObject().put("a", remote).put("b", legacy))
        val effort = FirstTurnModel("alpha", "one", "a", "persistent")
        assertTrue(effort.valid)
        assertFalse(effort.allowed("alpha", caps, catalog))
        val offered = provider.declaredEfforts(models)
        assertEquals(allowedReasoningEfforts.toList(), offered.getValue("b"))
        assertTrue("persistent" in offered.getValue("a"))
        val available = catalog.copy(providers = listOf(catalog.providers.first().copy(efforts = offered)))
        assertTrue(effort.allowed("alpha", caps, available))
        assertFalse(effort.copy(model = "b").allowed("alpha", caps, available))
        assertFalse(effort.allowed("alpha", caps.copy(reasoning = false), available))
        assertEquals("persistent", JSONObject().apply { effort.writeTo(this) }.getString("reasoning"))
        remote.put("persistent_reasoning", "true").put("reasoning_efforts", org.json.JSONArray(listOf("high", "persistent")))
        assertEquals(listOf("high"), provider.declaredEfforts(models)["a"])
        remote.put("persistent_reasoning", true).put("reasoning", false)
        assertNull(provider.declaredEfforts(models)["a"])
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertEquals("未知", reasoningEffortLabel(null, zhRes, HermesLocale.ZH_CN))
        assertEquals("关", reasoningEffortLabel("none", zhRes, HermesLocale.ZH_CN))
        assertEquals("持久", reasoningEffortLabel("persistent", zhRes, HermesLocale.ZH_CN))
    }

    @Test
    fun aDeferredChoiceNeedsAnIdleReadbackForTheIntendedModelAndLevel() {
        val requested = DeferredChoice("one", "a", "medium")
        val active = SessionParameterState(visible = true, provider = "ONE", model = "a", reasoningEffort = "medium")
        assertNull(requested.afterRead(active, running = false))
        assertEquals(requested, requested.afterRead(active, running = true))
        assertEquals(requested, requested.afterRead(active.copy(applying = true), running = false))
        assertEquals(ChoiceReview.Unverified, requested.afterRead(active.copy(reasoningEffort = null), false)?.review)
        assertEquals(ChoiceReview.Unverified, requested.afterRead(active.copy(provider = ""), false)?.review)
        assertEquals(ChoiceReview.Different, requested.afterRead(active.copy(reasoningEffort = "high"), false)?.review)
        assertEquals(ChoiceReview.Different, requested.afterRead(active.copy(model = "b"), false)?.review)
        assertEquals(ChoiceReview.Different, requested.afterRead(active.copy(provider = "two"), false)?.review)
        assertNull(requested.copy(effort = null).afterRead(active.copy(reasoningEffort = null), false))
    }

    @Test
    fun defaultsNeverCrossRoutesOrBecomeUnsupportedChoices() {
        fun forChoice(
            provider: String,
            model: String,
        ) = firstTurnParameters("alpha", caps, catalog, FirstTurnModel("alpha", provider, model))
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
        val legacy = firstTurnParameters("alpha", FirstTurnCapabilities(), catalog, null)
        assertTrue(legacy.visible)
        assertFalse(legacy.canSwitchModel)
        assertEquals(ControlIssue.Unsupported, legacy.modelIssue)
        assertEquals(ControlIssue.Unsupported, legacy.reasoningIssue)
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

        fun state(
            provider: String,
            vararg rows: JSONObject,
        ): SessionParameterState {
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

    @Test
    fun attachedAndPassiveReasoningNeverOverrideExplicitDefaultOrLeakAcrossModels() {
        val prevHigh =
            SessionParameterState(
                visible = true,
                provider = "one",
                model = "a",
                reasoningEffort = "high",
                canSwitchReasoning = true,
            )

        // Authoritative attached probe: explicit empty/null clears to default, "none" stays off, errors return null.
        assertEquals("high", resolveAttachedReasoningEffort(CachedProbeResult.Available("high")))
        assertEquals("none", resolveAttachedReasoningEffort(CachedProbeResult.Available("none")))
        assertNull(resolveAttachedReasoningEffort(CachedProbeResult.Available("")))
        assertNull(resolveAttachedReasoningEffort(CachedProbeResult.Available("   ")))
        assertNull(resolveAttachedReasoningEffort(CachedProbeResult.Available(null)))
        assertNull(resolveAttachedReasoningEffort(CachedProbeResult.Denied("forbidden")))
        assertNull(resolveAttachedReasoningEffort(CachedProbeResult.Unsupported))
        assertNull(resolveAttachedReasoningEffort(CachedProbeResult.ResourceUnavailable("missing")))

        // Passive snapshot: explicit empty or JSONObject.NULL means provider default (never keeps previous "high").
        assertNull(resolvePassiveReasoningEffort(JSONObject().put("reasoning_effort", ""), prevHigh, "one", "a"))
        assertNull(resolvePassiveReasoningEffort(JSONObject().put("reasoning_effort", JSONObject.NULL), prevHigh, "one", "a"))
        assertNull(
            resolvePassiveReasoningEffort(
                JSONObject().put("info", JSONObject().put("reasoning_effort", "")),
                prevHigh,
                "one",
                "a",
            ),
        )
        // Top-level explicit default beats nested info stale value.
        assertNull(
            resolvePassiveReasoningEffort(
                JSONObject()
                    .put("reasoning_effort", "")
                    .put("info", JSONObject().put("reasoning_effort", "medium")),
                prevHigh,
                "one",
                "a",
            ),
        )
        assertNull(
            resolveSeededReasoningEffort(
                JSONObject()
                    .put("reasoning_effort", JSONObject.NULL)
                    .put("info", JSONObject().put("reasoning_effort", "medium")),
                null,
            ),
        )
        // "none" stays explicitly off rather than collapsing to default null.
        assertEquals("none", resolvePassiveReasoningEffort(JSONObject().put("reasoning_effort", "none"), prevHigh, "one", "a"))
        assertEquals(
            "none",
            resolvePassiveReasoningEffort(
                JSONObject().put("info", JSONObject().put("reasoning_effort", "none")),
                prevHigh,
                "one",
                "a",
            ),
        )
        // Omitted field preserves same-model explicit level, but never leaks across model or provider switches.
        assertEquals("high", resolvePassiveReasoningEffort(JSONObject(), prevHigh, "ONE", "a"))
        assertNull(resolvePassiveReasoningEffort(JSONObject(), prevHigh, "one", "b"))
        assertNull(resolvePassiveReasoningEffort(JSONObject(), prevHigh, "two", "a"))
        assertNull(resolvePassiveReasoningEffort(null, prevHigh, "one", "b"))

        // Explicit choice -> reset to default -> reopen/seed round trip.
        val firstTurnHigh = FirstTurnModel("alpha", "one", "a", "high")
        assertNull(resolveSeededReasoningEffort(JSONObject().put("reasoning_effort", ""), firstTurnHigh))
        assertNull(resolveSeededReasoningEffort(JSONObject().put("reasoning_effort", JSONObject.NULL), firstTurnHigh))
        assertNull(
            resolveSeededReasoningEffort(
                JSONObject().put("info", JSONObject().put("reasoning_effort", "")),
                firstTurnHigh,
            ),
        )
        assertEquals("none", resolveSeededReasoningEffort(JSONObject().put("reasoning_effort", "none"), firstTurnHigh))
        assertEquals("high", resolveSeededReasoningEffort(JSONObject(), firstTurnHigh))
        assertNull(resolveSeededReasoningEffort(JSONObject(), null))
    }
}
