package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class ModelAdvancedTest {
    @Test
    fun modelPreferencesStoreRemembersAndRestoresReasoningAndFastModePerModel() {
        var now = 1_000L
        val backing = InMemoryModelPreferencesBacking()
        val store = ModelPreferencesStore(backing) { now++ }

        // Remember all 9 reasoning efforts & all 5 fast modes
        for (effort in listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent")) {
            val saved = store.rememberReasoningEffort("openai-api", "gpt-5.4", effort)
            assertEquals(effort, saved?.reasoningEffort)
        }
        for (mode in listOf("normal", "fast", "auto", "cold", "ultrafast")) {
            val saved = store.rememberFastMode("openai-api", "gpt-5.4", mode)
            assertEquals(mode, saved?.fastMode)
        }

        // Model A vs Model B switching automatically restores Model A's choices
        store.rememberBoth("anthropic", "claude-opus-4-6", effort = "xhigh", fastMode = "normal")
        store.rememberBoth("openai-api", "gpt-5.4", effort = "high", fastMode = "ultrafast")

        val restoredA =
            store.restoreForModel(
                provider = "anthropic",
                model = "claude-opus-4-6",
                supportedEfforts = listOf("low", "medium", "high", "xhigh", "max"),
                supportedFastModes = listOf("normal", "fast"),
            )
        assertEquals("xhigh", restoredA.reasoningEffort)
        assertEquals("normal", restoredA.fastMode)
        assertTrue(restoredA.restoredReasoning)
        assertTrue(restoredA.restoredFastMode)

        // Unsupported remembered effort falls back safely without leaking invalid option
        val filtered =
            store.restoreForModel(
                provider = "anthropic",
                model = "claude-opus-4-6",
                supportedEfforts = listOf("low", "medium"),
                fallbackEffort = "medium",
            )
        assertEquals("medium", filtered.reasoningEffort)
        assertFalse(filtered.restoredReasoning)

        // Re-instantiate over same backing verifies persistence
        val reloaded = ModelPreferencesStore(backing)
        val persistedB = reloaded.get("openai-api", "gpt-5.4")
        assertEquals("high", persistedB?.reasoningEffort)
        assertEquals("ultrafast", persistedB?.fastMode)

        // Invalid values rejected
        assertTrue(runCatching { store.rememberReasoningEffort("openai-api", "gpt-5.4", "supermax") }.isFailure)
        assertTrue(runCatching { store.rememberFastMode("openai-api", "gpt-5.4", "turbo") }.isFailure)

        // Clearing both removes entry cleanly
        store.rememberBoth("openai-api", "gpt-5.4", null, null)
        assertNull(store.get("openai-api", "gpt-5.4"))
    }

    @Test
    fun modelDisplayFormattersMatchUpstreamContextPriceAndMultiplierRules() {
        // Context window formatting (null/0 -> unknown, never "0")
        assertEquals("未知", ModelDisplayFormatters.formatContextWindow(null))
        assertEquals("未知", ModelDisplayFormatters.formatContextWindow(0L))
        assertEquals("128K", ModelDisplayFormatters.formatContextWindow(131_072L))
        assertEquals("200K", ModelDisplayFormatters.formatContextWindow(200_000L))
        assertEquals("1M", ModelDisplayFormatters.formatContextWindow(1_048_576L))
        assertEquals("1.5M", ModelDisplayFormatters.formatContextWindow(1_500_000L))
        assertEquals(
            "已覆盖 128K（自动检测 200K）",
            ModelDisplayFormatters.formatContextOverrideSummary(200_000L, 131_072L, 131_072L),
        )

        // Token pricing formatting
        assertEquals("订阅包含", ModelDisplayFormatters.formatTokenPricing(0.0, 0.0, isFree = true, subscriptionBilled = true))
        assertEquals("免费", ModelDisplayFormatters.formatTokenPricing(0.0, 0.0, isFree = true, subscriptionBilled = false))
        assertEquals("", ModelDisplayFormatters.formatTokenPricing(null, null))
        assertEquals(
            "$3 / $15 / 1M · 缓存 $0.3",
            ModelDisplayFormatters.formatTokenPricing(3.0, 15.0, cacheReadPerMillion = 0.3),
        )

        // Usage multiplier exact upstream parity (`model_picker_usage.py`)
        assertNull(ModelDisplayFormatters.parseUsageMultiplier(true))
        assertNull(ModelDisplayFormatters.parseUsageMultiplier(0))
        assertNull(ModelDisplayFormatters.parseUsageMultiplier(Double.NaN))
        assertNull(ModelDisplayFormatters.parseUsageMultiplier(100_001.0))
        assertEquals(0.25, ModelDisplayFormatters.parseUsageMultiplier(0.25)!!, 0.0001)

        assertEquals("<0.1×", ModelDisplayFormatters.formatUsageMultiplier(0.05))
        assertEquals("0.3×", ModelDisplayFormatters.formatUsageMultiplier(0.25)) // half-up matches TS Math.round
        assertEquals("3×", ModelDisplayFormatters.formatUsageMultiplier(3.0))
        assertEquals("15×", ModelDisplayFormatters.formatUsageMultiplier(15.0))
        assertEquals("", ModelDisplayFormatters.formatUsageChip(1.0, isFree = true, subscriptionBilled = true))
        assertEquals("免费", ModelDisplayFormatters.formatUsageChip(1.0, isFree = true, subscriptionBilled = false))
        assertEquals("0.4×", ModelDisplayFormatters.formatUsageChip(0.4))
    }

    @Test
    fun modelAdvancedClientHandlesFallbackAll11AuxSlotsPlusPluginsDelegationAndMoa() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "default" }

                // 1. Model info
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "model": "claude-sonnet-4-6",
                          "provider": "anthropic",
                          "auto_context_length": 200000,
                          "config_context_length": 128000,
                          "effective_context_length": 128000,
                          "capabilities": { "supports_tools": true, "supports_vision": true, "supports_reasoning": true, "context_window": 200000 }
                        }
                        """.trimIndent(),
                    ),
                )
                val info = client.getModelInfo()
                assertEquals("claude-sonnet-4-6", info.model)
                assertEquals(128000L, info.effectiveContextLength)
                assertEquals(true, info.capabilities.supportsReasoning)
                assertEquals("/api/model/info?profile=default", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                // 2. Fallback chain + min_switch_reset_seconds
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "fallback_providers": [
                            { "provider": "openrouter", "model": "openai/gpt-5.4" },
                            { "provider": "deepseek", "model": "deepseek-chat", "base_url": "https://api.deepseek.com/v1" }
                          ],
                          "fallback": { "min_switch_reset_seconds": 90 }
                        }
                        """.trimIndent(),
                    ),
                )
                val fb = client.getFallbackConfig()
                assertEquals(2, fb.fallbackProviders.size)
                assertEquals(90.0, fb.minSwitchResetSeconds, 0.001)
                assertEquals("/api/config?profile=default&include_defaults=false", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"ok":true}"""))
                client.saveFallbackConfig(fb.fallbackProviders, 120.0)
                val fbSaveReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PUT", fbSaveReq.method)
                val fbBody = JSONObject(fbSaveReq.body.readUtf8())
                assertEquals(120.0, fbBody.getJSONObject("config").getJSONObject("fallback").getDouble("min_switch_reset_seconds"), 0.001)
                assertEquals(2, fbBody.getJSONObject("config").getJSONArray("fallback_providers").length())

                // 3. ALL 11 canonical auxiliary task slots + plugin-registered slot
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "main": { "provider": "anthropic", "model": "claude-sonnet-4-6" },
                          "tasks": [
                            { "task": "vision", "provider": "openai-api", "model": "gpt-4o", "base_url": "", "reasoning_effort": "low", "local_endpoint": false },
                            { "task": "curator", "provider": "auto", "model": "", "base_url": "", "local_endpoint": false },
                            {
                              "task": "wiki_indexer",
                              "provider": "auto",
                              "model": "",
                              "base_url": "",
                              "label": "Memory Wiki Indexer",
                              "hint": "Summarizes wiki pages",
                              "plugin": "memory-wiki",
                              "inherit_from": "compression",
                              "effective": { "provider": "deepseek", "model": "deepseek-chat", "base_url": "" }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
                )
                val aux = client.getAuxiliaryModels()
                assertEquals(12, aux.tasks.size)
                assertEquals(3, aux.tasks.count { it.reported })
                assertFalse(aux.tasks.single { it.task == "compression" }.reported)
                assertEquals(
                    listOf(
                        "vision",
                        "compression",
                        "approval",
                        "mcp",
                        "title_generation",
                        "review",
                        "voice_chat",
                        "triage_specifier",
                        "kanban_decomposer",
                        "profile_describer",
                        "curator",
                    ),
                    aux.tasks.take(11).map { it.task },
                )
                val pluginSlot = aux.tasks[11]
                assertTrue(pluginSlot.isPluginSlot)
                assertEquals("wiki_indexer", pluginSlot.task)
                assertEquals("memory-wiki", pluginSlot.plugin)
                assertEquals("compression", pluginSlot.inheritFrom)
                assertEquals("deepseek-chat", pluginSlot.effective?.model)
                assertEquals("/api/model/auxiliary?profile=default", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                // Expensive-model confirmation + explicit null reasoning_effort clear
                server.enqueue(
                    jsonResponse(
                        """{"ok":false,"scope":"auxiliary","provider":"anthropic","model":"claude-opus-4-6","confirm_required":true,"confirm_message":"High cost"}""",
                    ),
                )
                val warnOutcome =
                    client.setAuxiliaryModel(
                        task = "review",
                        provider = "anthropic",
                        model = "claude-opus-4-6",
                        reasoningEffort = null,
                        includeReasoningEffort = true,
                    )
                assertTrue(warnOutcome is ModelSetOutcome.ConfirmationRequired)
                val auxReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("/api/model/set?profile=default", auxReq.path)
                val auxReqBody = JSONObject(auxReq.body.readUtf8())
                assertTrue(auxReqBody.has("reasoning_effort") && auxReqBody.isNull("reasoning_effort"))

                server.enqueue(jsonResponse("""{"ok":true,"scope":"auxiliary","reset":true}"""))
                val resetOutcome = client.resetAllAuxiliaryModels()
                assertTrue(resetOutcome is ModelSetOutcome.Applied)
                val resetBody = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
                assertEquals("__reset__", resetBody.getString("task"))

                // 4. Delegation routing (/api/delegation/routing + PUT /api/delegation/*)
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "configured": "model_map",
                          "blocked_reason": null,
                          "backends": [
                            { "name": "default", "description": "Default", "available": true, "builtin": true },
                            { "name": "model_map", "description": "Named routes", "available": true, "builtin": false }
                          ],
                          "model_map": {
                            "default": "fast-coder",
                            "options": [
                              {
                                "name": "fast-coder",
                                "description": "Quick coding subagent",
                                "provider": "deepseek",
                                "model": "deepseek-chat",
                                "reasoning_effort": "medium",
                                "service_tier": "fast",
                                "api_key": "«redacted:sk-...99»"
                              }
                            ]
                          },
                          "profile_routes": {
                            "default": "researcher",
                            "profiles": [
                              { "name": "researcher", "description": "Web research specialist" }
                            ]
                          },
                          "profiles": ["default", "researcher"]
                        }
                        """.trimIndent(),
                    ),
                )
                val delegation = client.getDelegationRouting()
                assertEquals("model_map", delegation.configured)
                assertEquals("fast-coder", delegation.modelMap.defaultRoute)
                assertEquals("«redacted:sk-...99»", delegation.modelMap.options[0].apiKeyPreview)
                assertEquals(listOf("default", "researcher"), delegation.availableProfiles)
                assertEquals("/api/delegation/routing?profile=default", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"ok":true,"backend":"profile_routes"}"""))
                assertEquals("profile_routes", client.selectDelegationBackend("profile_routes"))
                assertEquals("/api/delegation/backend?profile=default", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(
                    jsonResponse(
                        """{"ok":true,"model_map":{"options":[{"name":"fast-coder","description":"Quick coding subagent","provider":"deepseek","model":"deepseek-chat"}],"default":"fast-coder"}}""",
                    ),
                )
                client.saveDelegationModelMap(delegation.modelMap.options, "fast-coder")
                val mapReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PUT", mapReq.method)
                assertEquals("/api/delegation/backends/model_map?profile=default", mapReq.path)
                val mapSent = JSONObject(mapReq.body.readUtf8())
                assertEquals("«redacted:sk-...99»", mapSent.getJSONArray("options").getJSONObject(0).getString("api_key"))

                server.enqueue(
                    jsonResponse(
                        """{"ok":true,"profile_routes":{"profiles":[{"name":"researcher","description":"Web research specialist"}],"default":"researcher"}}""",
                    ),
                )
                client.saveDelegationProfileRoutes(delegation.profileRoutes.profiles, "researcher")
                val profReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PUT", profReq.method)
                assertEquals("/api/delegation/backends/profile_routes?profile=default", profReq.path)

                // 5. MoA presets (/api/model/moa)
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "default_preset": "balanced",
                          "active_preset": "balanced",
                          "save_traces": true,
                          "privacy_filter": "display",
                          "presets": {
                            "balanced": {
                              "reference_models": [
                                { "provider": "anthropic", "model": "claude-sonnet-4-6", "reasoning_effort": "medium", "enabled": true },
                                { "provider": "openai-api", "model": "gpt-5.4", "enabled": true }
                              ],
                              "aggregator": { "provider": "anthropic", "model": "claude-opus-4-6", "enabled": true },
                              "reference_timeout": 180.0,
                              "degraded_reference_policy": "loud",
                              "enabled": true
                            }
                          }
                        }
                        """.trimIndent(),
                    ),
                )
                val moa = client.getMoaConfig()
                assertEquals("balanced", moa.defaultPreset)
                assertEquals(2, moa.presets["balanced"]!!.referenceModels.size)
                assertEquals(180.0, moa.presets["balanced"]!!.referenceTimeout!!, 0.001)
                assertEquals("/api/model/moa?profile=default", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(
                    jsonResponse(
                        """{"ok":true,"default_preset":"balanced","active_preset":"balanced","privacy_filter":"display","presets":{"balanced":{"reference_models":[{"provider":"anthropic","model":"claude-sonnet-4-6","enabled":true}],"aggregator":{"provider":"anthropic","model":"claude-opus-4-6","enabled":true},"degraded_reference_policy":"silent","enabled":true}}}""",
                    ),
                )
                val savedMoa =
                    client.saveMoaConfig(
                        moa.copy(
                            presets =
                                mapOf(
                                    "balanced" to
                                        moa.presets["balanced"]!!.copy(degradedReferencePolicy = "silent"),
                                ),
                        ),
                    )
                assertEquals("silent", savedMoa.presets["balanced"]!!.degradedReferencePolicy)
                val moaPut = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PUT", moaPut.method)
                assertEquals("/api/model/moa?profile=default", moaPut.path)
                val moaSent = JSONObject(moaPut.body.readUtf8())
                assertFalse(moaSent.has("save_traces") || moaSent.has("trace_dir") || moaSent.has("privacy_filter"))
                // The native presets endpoint ignores privacy updates. The actual
                // settings reside in /api/config and must be verified independently.
                val before = """{"moa":{"trace_dir":"traces/moa","save_traces":false,"privacy_filter":"display","presets":{"kept":{}}}}"""
                server.enqueue(jsonResponse(before))
                val privacy = client.getMoaPrivacy()
                assertEquals("display", privacy.privacyFilter)
                assertFalse(privacy.saveTraces)
                assertEquals("/api/config?profile=default", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
                server.enqueue(jsonResponse(before))
                server.enqueue(jsonResponse("""{"ok":true}"""))
                server.enqueue(jsonResponse(before.replace("false", "true").replace("display", "full")))
                val saved = client.saveMoaPrivacy(privacy, privacy.copy(saveTraces = true, privacyFilter = "full"))
                assertTrue(saved.saveTraces)
                assertEquals("traces/moa", saved.traceDir)
                assertEquals("full", saved.privacyFilter)
                assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
                val patch = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PUT", patch.method)
                assertEquals("/api/config?profile=default", patch.path)
                val block = JSONObject(patch.body.readUtf8()).getJSONObject("config").getJSONObject("moa")
                assertTrue(block.getBoolean("save_traces"))
                assertEquals("full", block.getString("privacy_filter"))
                assertEquals(2, block.length())
                assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
            }
        }

    @Test
    fun advancedReasoningNormalizationAcceptsPersistentAndMapsOffToNone() =
        runTest {
            assertEquals("none", normalizeAdvancedReasoningEffort("off"))
            assertEquals("persistent", normalizeAdvancedReasoningEffort("persistent"))
            assertNull(normalizeAdvancedReasoningEffort("superhigh"))

            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "default" }
                server.enqueue(jsonResponse("""{"ok":true,"scope":"auxiliary","provider":"anthropic","model":"claude-sonnet-4-6"}"""))
                client.setAuxiliaryModel(
                    task = "review",
                    provider = "anthropic",
                    model = "claude-sonnet-4-6",
                    reasoningEffort = "off",
                    includeReasoningEffort = true,
                )
                val auxBody = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
                assertEquals("none", auxBody.getString("reasoning_effort"))

                server.enqueue(jsonResponse("""{"ok":true,"model_map":{"options":[],"default":null}}"""))
                client.saveDelegationModelMap(
                    listOf(
                        DelegationModelRoute(
                            name = "deep-reasoner",
                            description = "Long reasoning tasks",
                            provider = "openai-api",
                            model = "gpt-5.4",
                            reasoningEffort = "persistent",
                        ),
                    ),
                    "deep-reasoner",
                )
                val mapBody = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
                assertEquals("persistent", mapBody.getJSONArray("options").getJSONObject(0).getString("reasoning_effort"))
            }
        }

    @Test
    fun modelAdvancedClientValidatesFallbackDelegationAndMoaBeforeSending() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http)
                assertTrue(runCatching { client.saveFallbackConfig(emptyList(), -5.0) }.isFailure)
                assertTrue(runCatching { client.saveFallbackConfig(listOf(FallbackProviderEntry("", "m1")), 0.0) }.isFailure)
                assertTrue(
                    runCatching {
                        client.saveDelegationModelMap(
                            listOf(
                                DelegationModelRoute("r1", "desc", "openai-api", "gpt-5.4", serviceTier = "cold"),
                            ),
                            "r1",
                        )
                    }.isFailure,
                )
                assertTrue(
                    runCatching {
                        client.saveDelegationProfileRoutes(
                            listOf(DelegationProfileRoute("researcher")),
                            defaultProfile = "nonexistent",
                        )
                    }.isFailure,
                )
                assertTrue(
                    runCatching {
                        client.saveMoaConfig(
                            MoaConfigSnapshot(
                                defaultPreset = "p1",
                                presets =
                                    mapOf(
                                        "p1" to
                                            MoaPresetConfig(
                                                referenceModels = emptyList(),
                                                aggregator = MoaModelSlotConfig("anthropic", "claude-opus-4-6"),
                                            ),
                                    ),
                            ),
                        )
                    }.isFailure,
                )
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun editingOnePolicyNeverEchoesExistingCredentialsOrOtherSettings() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "work" }
                val original = FallbackConfigSnapshot(listOf(FallbackProviderEntry("a", "b", keyEnv = "TEST_KEY")), 10.0)
                server.enqueue(jsonResponse("""{"ok":true}"""))
                client.saveFallbackConfig(original.fallbackProviders, 120.0, baseline = original)
                val threshold = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).getJSONObject("config")
                assertEquals(1, threshold.length())
                assertEquals(120.0, threshold.getJSONObject("fallback").getDouble("min_switch_reset_seconds"), 0.001)
                val settings = AuxiliaryGlobalConfig(3, false, "old", listOf("https://service.invalid"))
                server.enqueue(jsonResponse("""{"ok":true}"""))
                client.saveAuxiliaryGlobalConfig(settings.copy(freeOnly = true), baseline = settings)
                val patch = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).getJSONObject("config")
                assertEquals(1, patch.getJSONObject("auxiliary").length())
                assertTrue(patch.getJSONObject("auxiliary").getBoolean("free_only"))
                client.saveAuxiliaryGlobalConfig(settings, baseline = settings)
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun reorderingUnnamedFallbacksCarriesOnlyTheirOriginalVariableReferences() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "work" }
                val pointer = "\${LOCAL_TEST_REFERENCE}"
                val response =
                    """{"fallback_providers":[{"provider":"x","model":"shared","api_key":"$pointer","flag":true},""" +
                        """{"provider":"y","model":"shared","key_env":"Y_TEST_KEY"}],"unrelated":{"api_key":"private-fixture"}}"""
                server.enqueue(jsonResponse(response))
                val original = client.getFallbackConfig()
                assertEquals("/api/config?profile=work&include_defaults=false", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
                assertTrue(original.canReplaceRoutes)
                assertFalse(original.toString().contains(pointer))
                server.enqueue(jsonResponse("""{"ok":true}"""))
                client.saveFallbackConfig(original.fallbackProviders.reversed(), 0.0, baseline = original)
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("/api/config?profile=work", request.path)
                val config = JSONObject(request.body.readUtf8()).getJSONObject("config")
                assertEquals(1, config.length())
                val list = config.getJSONArray("fallback_providers")
                assertEquals(2, list.length())
                assertEquals("y", list.getJSONObject(0).getString("provider"))
                assertEquals("Y_TEST_KEY", list.getJSONObject(0).getString("key_env"))
                assertFalse(list.getJSONObject(0).has("api_key"))
                assertEquals("x", list.getJSONObject(1).getString("provider"))
                assertEquals(pointer, list.getJSONObject(1).getString("api_key"))
                assertTrue(list.getJSONObject(1).getBoolean("flag"))
                val bad = original.fallbackProviders.first().copy(provider = "z")
                assertTrue(runCatching { client.saveFallbackConfig(listOf(bad), 0.0, baseline = original) }.isFailure)
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun aMaskedOrLiteralKeyBlocksWholeArrayEditsButNeverLeaksIntoAThresholdPatch() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "work" }
                for (value in listOf("«redacted:preview»", "xxxx...yyyy", "explicit-test-value")) {
                    val data = """{"fallback_providers":[{"provider":"x","model":"one","api_key":"$value"}]}"""
                    server.enqueue(jsonResponse(data))
                    val original = client.getFallbackConfig()
                    assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
                    assertFalse(original.canReplaceRoutes)
                    assertFalse(original.toString().contains(value))
                    val remove = runCatching { client.saveFallbackConfig(emptyList(), 0.0, baseline = original) }.exceptionOrNull()
                    assertTrue(remove is ApiException)
                    assertFalse(remove.toString().contains(value))
                    server.enqueue(jsonResponse("""{"ok":true}"""))
                    client.saveFallbackConfig(original.fallbackProviders, 60.0, baseline = original)
                    val patch = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
                    assertFalse(patch.contains(value))
                    assertFalse(patch.contains("fallback_providers"))
                    assertEquals(
                        60.0,
                        JSONObject(patch)
                            .getJSONObject("config")
                            .getJSONObject("fallback")
                            .getDouble("min_switch_reset_seconds"),
                        0.001,
                    )
                }
                assertEquals(6, server.requestCount)
            }
        }

    @Test
    fun generatedExamplesCannotEnterTheFirstSavedMoaPresetOrAnUnrelatedPrivacyPatch() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "work" }
                val preset =
                    """{"reference_models":[{"provider":"source","model":"a"}],""" +
                        """"aggregator":{"provider":"sink","model":"b"},"fanout":"user_turn"}"""
                val effective = """{"default_preset":"default","presets":{"default":$preset}}"""
                val privacyOnly = """{"moa":{"privacy_filter":"full","save_traces":false}}"""
                server.enqueue(jsonResponse(effective))
                server.enqueue(jsonResponse(privacyOnly))
                val empty = client.getMoaWorkspace()
                assertTrue(empty.presets.isEmpty())
                assertEquals("/api/model/moa?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
                assertEquals("/api/config?profile=work&include_defaults=false", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
                val desired =
                    MoaPresetConfig(listOf(MoaModelSlotConfig("source", "a")), MoaModelSlotConfig("sink", "b"), fanout = "user_turn")
                val first = MoaConfigSnapshot("work", "", mapOf("work" to desired))
                val named = """{"ok":true,"default_preset":"work","presets":{"work":$preset}}"""
                server.enqueue(jsonResponse(named))
                assertEquals(first, client.saveMoaConfig(first))
                val posted = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
                assertEquals("work", posted.getString("default_preset"))
                assertEquals(
                    setOf("work"),
                    posted
                        .getJSONObject("presets")
                        .keys()
                        .asSequence()
                        .toSet(),
                )
                assertFalse(posted.has("save_traces") || posted.has("privacy_filter") || posted.has("trace_dir"))
                server.enqueue(jsonResponse(named))
                server.enqueue(jsonResponse("""{"moa":$named}"""))
                assertEquals(first, client.getMoaWorkspace())
                val recursive = desired.copy(aggregator = MoaModelSlotConfig("moa", "work"))
                assertTrue(runCatching { client.saveMoaConfig(first.copy(presets = mapOf("work" to recursive))) }.isFailure)
                assertEquals(5, server.requestCount)
            }
        }

    @Test
    fun inheritedOrUnrepresentedMoaFieldsNeverBecomeAnUnrequestedReplacement() =
        runTest {
            withHttpsServer { server, http ->
                var allowed = true
                val access = ModelWorkspaceAccess(ServiceAvailability(local = true), "work", "synthetic", { allowed }, {})
                val client = ModelAdvancedClient(server.url("/"), http, access) { "work" }
                val base = """{"reference_models":[{"provider":"a","model":"b"}],"aggregator":{"provider":"c","model":"d"}}"""
                val supplied = """{"default_preset":"work","presets":{"work":$base}}"""
                server.enqueue(jsonResponse(supplied))
                server.enqueue(jsonResponse("""{"moa":${supplied.replace("\"model\":\"d\"", "\"model\":\"d\",\"future\":true")}}"""))
                val locked = client.getMoaWorkspace()
                assertTrue(locked.readOnly)
                assertTrue(runCatching { client.saveMoaConfig(locked) }.isFailure)
                // A managed override and a flattened variable-backed slot must
                // not be copied from a normalized server response into the profile.
                val variable = "\${MODEL_REF}"
                val unresolved = base.replace("\"b\"", "\"$variable\"")
                listOf(unresolved, supplied.replace("\"d\"", "\"different\"")).forEach { settings ->
                    server.enqueue(jsonResponse(supplied))
                    server.enqueue(jsonResponse("""{"moa":$settings}"""))
                    assertTrue(client.getMoaWorkspace().readOnly)
                }
                server.enqueue(jsonResponse(supplied))
                server.enqueue(jsonResponse("""{"moa":{"presets":{"moved":$base}}}"""))
                assertTrue(runCatching { client.getMoaWorkspace() }.isFailure)
                allowed = false
                assertTrue(runCatching { client.getMoaWorkspace() }.isFailure)
                assertEquals(8, server.requestCount)
            }
        }

    @Test
    fun privacyReceiptMustMatchAnIndependentReadWithoutEnablingRecordingOrReplayingWrites() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "work" }
                val before =
                    """{"moa":{"save_traces":false,"trace_dir":"private","privacy_filter":"display",""" +
                        """"presets":{"named":{}}},"api_key":"not-a-real-key"}"""
                val stored = MoaPrivacySettings(false, "private", "display")
                val desired = stored.copy(privacyFilter = "full")
                server.enqueue(jsonResponse(before))
                server.enqueue(jsonResponse("""{"ok":true}"""))
                server.enqueue(jsonResponse(before))
                val error = runCatching { client.saveMoaPrivacy(stored, desired) }.exceptionOrNull() as ApiException
                assertTrue(error.maybeAccepted)
                assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
                val request = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("/api/config?profile=work", request.path)
                val raw = request.body.readUtf8()
                assertFalse(raw.contains("api_key") || raw.contains("trace_dir") || raw.contains("presets") || raw.contains("save_traces"))
                val patch = JSONObject(raw)
                assertEquals("work", patch.getString("profile"))
                assertEquals("full", patch.getJSONObject("config").getJSONObject("moa").getString("privacy_filter"))
                assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
                server.enqueue(jsonResponse(before.replace("false", "true")))
                val conflict = runCatching { client.saveMoaPrivacy(stored, desired) }.exceptionOrNull() as ApiException
                assertEquals(409, conflict.httpCode)
                assertEquals("GET", server.takeRequest(2, TimeUnit.SECONDS)!!.method)
                assertEquals(4, server.requestCount)
            }
        }

    @Test
    fun providerAndBotRouteEditsPreserveUneditedNativeFieldsAndNeverMoveAStoredKey() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "work" }
                val route =
                    """{"name":"one","description":"Summarize","provider":"one","model":"m","api_key":"«redacted:abc»",""" +
                        """"request_overrides":{"temperature":0.8},"feature_x":false,"disabled_option":null,""" +
                        """"fallback_providers":[{"provider":"two","model":"m","api_mode":"chat_completions",""" +
                        """"key_env":"SECOND_KEY","label":"spare"}]}"""
                val map = """{"options":[$route],"default":"one"}"""
                server.enqueue(
                    jsonResponse("""{"configured":"model_map","model_map":$map,"profile_routes":{"profiles":[]},"profiles":["work"]}"""),
                )
                val loaded = client.getDelegationRouting()
                val row = loaded.modelMap.options.single()
                val switched = row.copy(provider = "other")
                val redirect = runCatching { client.saveDelegationModelMap(listOf(switched), "one") }.exceptionOrNull()
                assertEquals(400, (redirect as ApiException).httpCode)
                assertEquals(1, server.requestCount)
                server.enqueue(jsonResponse("""{"ok":true,"model_map":$map}"""))
                client.saveDelegationModelMap(listOf(row.copy(name = "renamed")), "renamed")
                server.takeRequest(2, TimeUnit.SECONDS)
                val actual = JSONObject(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).getJSONArray("options").getJSONObject(0)
                assertEquals("one", actual.getString("original_name"))
                assertEquals("«redacted:abc»", actual.getString("api_key"))
                assertEquals(0.8, actual.getJSONObject("request_overrides").getDouble("temperature"), 0.001)
                assertFalse(actual.getBoolean("feature_x"))
                assertTrue(actual.has("disabled_option") && actual.isNull("disabled_option"))
                val fallback = actual.getJSONArray("fallback_providers").getJSONObject(0)
                assertEquals("SECOND_KEY", fallback.getString("key_env"))
                assertEquals("chat_completions", fallback.getString("api_mode"))
                assertEquals("spare", fallback.getString("label"))
            }
        }

    @Test
    fun auxiliaryResetAndSingleAssignmentsCannotAcknowledgeOneAnother() =
        runTest {
            withHttpsServer { server, http ->
                val client = ModelAdvancedClient(server.url("/"), http) { "work" }
                server.enqueue(jsonResponse("""{"ok":true,"scope":"auxiliary","provider":"auto","model":""}"""))
                assertTrue(runCatching { client.resetAllAuxiliaryModels() }.isFailure)
                server.enqueue(jsonResponse("""{"ok":true,"scope":"auxiliary","reset":true}"""))
                assertTrue(runCatching { client.setAuxiliaryModel("review", "auto", "") }.isFailure)
                server.enqueue(jsonResponse("""{"ok":true,"scope":"auxiliary","tasks":["review"],"provider":"one","model":"wrong"}"""))
                assertTrue(runCatching { client.setAuxiliaryModel("review", "one", "right") }.isFailure)
                server.enqueue(
                    jsonResponse(
                        """{"ok":true,"scope":"auxiliary","tasks":["review"],"provider":"one","model":"right","reasoning_effort":"high"}""",
                    ),
                )
                assertTrue(
                    runCatching {
                        client.setAuxiliaryModel("review", "one", "right", reasoningEffort = null, includeReasoningEffort = true)
                    }.isFailure,
                )
                assertEquals(4, server.requestCount)
            }
        }

    @Test
    fun emptyTaskWrongBotAndStaleReceiptsCannotBeAcceptedAsSingleTaskEdits() =
        runTest {
            withHttpsServer { server, http ->
                var valid = true
                val access = ModelWorkspaceAccess(ServiceAvailability(local = true), "work", "synthetic", { valid }, {})
                val client = ModelAdvancedClient(server.url("/"), http, access) { "work" }
                assertTrue(runCatching { client.setAuxiliaryModel(" ", "auto", "") }.isFailure)
                assertTrue(runCatching { client.resetAllAuxiliaryModels("other") }.isFailure)
                assertTrue(runCatching { client.setAuxiliaryModel("review", "one", "m", apiKey = "«redacted:abc»") }.isFailure)
                assertEquals(0, server.requestCount)
                server.enqueue(jsonResponse("""{"ok":false,"scope":"auxiliary"}"""))
                val negative = runCatching { client.setAuxiliaryModel("review", "one", "m") }.exceptionOrNull() as ApiException
                assertTrue(negative.maybeAccepted)
                server.enqueue(jsonResponse("""{"ok":true,"scope":"auxiliary","tasks":["other"]}"""))
                val wrong = runCatching { client.setAuxiliaryModel("review", "one", "m") }.exceptionOrNull() as ApiException
                assertTrue(wrong.maybeAccepted)
                server.enqueue(jsonResponse("""{"ok":false,"scope":"auxiliary","confirm_required":true,"provider":"other","model":"m"}"""))
                assertTrue(runCatching { client.setAuxiliaryModel("review", "one", "m") }.isFailure)
                server.enqueue(jsonResponse("""{"ok":true}"""))
                assertTrue(runCatching { client.getFallbackConfig() }.isFailure)
                valid = false
                assertTrue(runCatching { client.saveFallbackConfig(emptyList(), 0.0) }.isFailure)
                assertEquals(4, server.requestCount)
            }
        }

    private fun jsonResponse(body: String): MockResponse = MockResponse().addHeader("Content-Type", "application/json").setBody(body)

    private suspend fun withHttpsServer(block: suspend (MockWebServer, OkHttpClient) -> Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val http = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.start()
            block(server, http)
        }
    }
}
