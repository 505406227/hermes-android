package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTest {
    @Test
    fun onboardingPersistsProgressSkipReplayAndAccountIsolation() {
        val prefs = InMemoryOnboardingPrefs()
        val accountA = OnboardingStore(prefs, scopeKey = "server-a:user-1")
        val accountB = OnboardingStore(prefs, scopeKey = "server-b:user-2")

        assertTrue(accountA.state.value.shouldShowInitialFlow)
        assertEquals(OnboardingStep.WELCOME_CONNECTION, accountA.state.value.currentStep)

        accountA.selectConnection(OnboardingConnectionChoice.LOCAL_DEVICE)
        accountA.advanceStep()
        assertEquals(OnboardingStep.PROVIDER_SETUP, accountA.state.value.currentStep)
        assertTrue(OnboardingStep.WELCOME_CONNECTION in accountA.state.value.completedSteps)

        accountA.skipOnboarding(currentVersionCode = 47)
        assertFalse(accountA.state.value.shouldShowInitialFlow)
        assertTrue(accountA.state.value.skipped)

        // Account B stays completely independent.
        assertTrue(accountB.state.value.shouldShowInitialFlow)
        assertNull(accountB.state.value.selectedConnection)

        // Cold restart preserves skipped state; replay re-opens cleanly.
        val reopenedA = OnboardingStore(prefs, scopeKey = "server-a:user-1")
        assertFalse(reopenedA.state.value.shouldShowInitialFlow)
        reopenedA.replayOnboarding()
        assertTrue(reopenedA.state.value.shouldShowInitialFlow)
        assertEquals(OnboardingStep.WELCOME_CONNECTION, reopenedA.state.value.currentStep)
        reopenedA.dismissReplay()
        assertFalse(reopenedA.state.value.shouldShowInitialFlow)

        // Closing a replay on an already-completed onboarding preserves completed=true, skipped=false.
        val completedStore = OnboardingStore(prefs, scopeKey = "server-c:user-3")
        completedStore.completeOnboarding(currentVersionCode = 47)
        assertTrue(completedStore.state.value.completed)
        assertFalse(completedStore.state.value.skipped)
        completedStore.replayOnboarding()
        assertTrue(completedStore.state.value.shouldShowInitialFlow)
        completedStore.skipOnboarding(currentVersionCode = 47)
        assertTrue(completedStore.state.value.completed)
        assertFalse(completedStore.state.value.skipped)
        assertFalse(completedStore.state.value.replaying)
        assertFalse(completedStore.state.value.shouldShowInitialFlow)
    }

    @Test
    fun discoveryCuesAreSceneGatedNeverClashWithOnboardingAndSupportReplay() {
        val prefs = InMemoryOnboardingPrefs()
        val store = OnboardingStore(prefs, scopeKey = "default")

        // While initial onboarding is active, no scene cue or What's New may interrupt.
        assertNull(store.nextCueForScene(FeatureScene.CHAT_FIRST_OPEN))
        assertNull(store.nextCueForScene(FeatureScene.WEB_PREVIEW_COMMENT_MODE))
        assertFalse(store.shouldShowWhatsNew(currentVersionCode = 47))

        // Finish onboarding on version 47 -> brand-new install must NOT trigger What's New for 47.
        store.completeOnboarding(currentVersionCode = 47)
        assertFalse(store.shouldShowWhatsNew(currentVersionCode = 47))

        // Arriving at Web Preview Comment Mode triggers its cue exactly once.
        val webCue = store.nextCueForScene(FeatureScene.WEB_PREVIEW_COMMENT_MODE)
        assertNotNull(webCue)
        assertEquals("cue_web_comment_mode", webCue?.id)
        store.markCueSeen(webCue!!.id)
        assertNull(store.nextCueForScene(FeatureScene.WEB_PREVIEW_COMMENT_MODE))

        // Unvisited scene still has its cue ready.
        val starMapCue = store.nextCueForScene(FeatureScene.MEMORY_STAR_MAP)
        assertNotNull(starMapCue)
        store.dismissCue(starMapCue!!.id)
        assertNull(store.nextCueForScene(FeatureScene.MEMORY_STAR_MAP))

        // Replay resets all seen/dismissed cues.
        store.replayAllDiscovery()
        assertNotNull(store.nextCueForScene(FeatureScene.WEB_PREVIEW_COMMENT_MODE))
        assertNotNull(store.nextCueForScene(FeatureScene.MEMORY_STAR_MAP))

        // Upgrade to version 48 triggers What's New once until acknowledged.
        assertTrue(store.shouldShowWhatsNew(currentVersionCode = 48))
        store.markWhatsNewSeen(48)
        assertFalse(store.shouldShowWhatsNew(currentVersionCode = 48))
    }

    @Test
    fun staleRemoteReconciliationCannotClobberNewerLocalUserAction() {
        val prefs = InMemoryOnboardingPrefs()
        val store = OnboardingStore(prefs, scopeKey = "default")
        val revBefore = store.state.value.localRevision

        // User skips locally before slow remote onboarding.state arrives.
        store.skipOnboarding(currentVersionCode = 47)

        val staleRemote =
            RemoteOnboardingState(
                completed = false,
                skipped = false,
                activeRunId = "run-old",
                currentBeat = OnboardingStep.PROVIDER_SETUP.id,
                selectedThemeId = "nous",
                selectedAccent = "preset:nous",
                updatedAtEpochSeconds = 100L,
            )
        assertFalse(store.reconcileRemote(staleRemote, capturedRevision = revBefore))
        assertTrue(store.state.value.skipped)
        assertNull(store.state.value.remoteRunId)

        // Fresh reconciliation at current revision succeeds and merges non-destructive fields.
        val currentRev = store.state.value.localRevision
        val freshRemote = staleRemote.copy(activeRunId = "run-new", selectedThemeId = "catppuccin")
        assertTrue(store.reconcileRemote(freshRemote, capturedRevision = currentRev))
        assertTrue(store.state.value.skipped)
        assertEquals("run-new", store.state.value.remoteRunId)
        assertEquals("catppuccin", store.state.value.selectedPresetId)
    }

    @Test
    fun rpcClientAndServerRequestParsersMatchUpstreamContracts() =
        runBlocking {
            // Primary path: Gateway WS JSON-RPC transport (NativeGatewayConnection.call equivalent)
            val wsCalls = mutableListOf<Pair<String, JSONObject>>()
            val wsClient =
                OnboardingRpcClient(
                    transport =
                        OnboardingGatewayTransport { method, params ->
                            wsCalls.add(method to params)
                            when (method) {
                                "onboarding.state" ->
                                    JSONObject()
                                        .put("completed", false)
                                        .put("skipped", false)
                                        .put("run_id", "ws-run-1")
                                        .put("current_beat", "basic_preferences")
                                        .put("theme_id", "nous")
                                "onboarding.skip" -> JSONObject().put("completed", false).put("skipped", true)
                                else -> JSONObject().put("completed", false).put("skipped", false).put("run_id", "ws-run-1")
                            }
                        },
                )
            val wsState = wsClient.fetchState()
            assertEquals("ws-run-1", wsState.activeRunId)
            assertEquals("nous", wsState.selectedThemeId)
            wsClient.start(OnboardingConnectionChoice.LOCAL_DEVICE)
            wsClient.setRun("ws-run-1", OnboardingStep.FIRST_AGENT)
            assertTrue(wsClient.skip("user_skipped", sessionId = "ws-sess-1").skipped)
            assertEquals(
                listOf("onboarding.state", "onboarding.start", "onboarding.set_run", "onboarding.skip"),
                wsCalls.map { it.first },
            )

            // Optional hardened HTTP fallback transport
            val server = MockWebServer()
            server.start()
            try {
                fun enqueueResult(result: JSONObject) {
                    server.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(JSONObject().put("jsonrpc", "2.0").put("id", "1").put("result", result).toString()),
                    )
                }
                enqueueResult(
                    JSONObject()
                        .put("completed", false)
                        .put("skipped", false)
                        .put("run_id", "run-123")
                        .put("current_beat", "basic_preferences")
                        .put("theme_id", "nous")
                        .put("accent", "preset:nous"),
                )
                enqueueResult(JSONObject().put("completed", false).put("skipped", false).put("run_id", "run-123"))
                enqueueResult(JSONObject().put("completed", false).put("skipped", false).put("run_id", "run-123").put("current_beat", "first_agent"))
                enqueueResult(JSONObject().put("completed", false).put("skipped", true))

                val client =
                    OnboardingRpcClient.forHttp(
                        endpoint = server.url("/api/rpc"),
                        authHeader = { "Bearer synthetic-token" },
                    )
                val fetched = client.fetchState()
                assertEquals("run-123", fetched.activeRunId)
                assertEquals("basic_preferences", fetched.currentBeat)
                assertEquals("nous", fetched.selectedThemeId)

                client.start(OnboardingConnectionChoice.SELF_HOSTED)
                client.setRun("run-123", OnboardingStep.FIRST_AGENT)
                val skipped = client.skip("user_skipped", sessionId = "sess-123")
                assertTrue(skipped.skipped)

                val methods = List(4) { JSONObject(server.takeRequest().body.readUtf8()).getString("method") }
                assertEquals(listOf("onboarding.state", "onboarding.start", "onboarding.set_run", "onboarding.skip"), methods)
            } finally {
                server.shutdown()
            }

            // Server-to-client onboarding request parsing
            val beat =
                parseOnboardingServerRequest(
                    "setup_beat",
                    JSONObject().put("beat_id", "welcome").put("title", "Hi").put("prompt", "Ready?"),
                ) as OnboardingServerRequest.SetupBeat
            assertEquals("welcome", beat.beatId)

            val tour =
                parseOnboardingServerRequest(
                    "tour",
                    JSONObject()
                        .put("scene", "capabilities_center")
                        .put("steps", JSONArray().put(JSONObject().put("title", "Step 1").put("body", "Details"))),
                ) as OnboardingServerRequest.Tour
            assertEquals(1, tour.steps.size)

            val pick =
                parseOnboardingServerRequest(
                    "theme.pick",
                    JSONObject().put("presets", JSONArray().put("nous").put("catppuccin")).put("allow_custom_accent", true),
                ) as OnboardingServerRequest.ThemePick
            assertEquals(listOf("nous", "catppuccin"), pick.suggestedPresetIds)

            val apply =
                parseOnboardingServerRequest(
                    "theme.apply",
                    JSONObject().put("preset_id", "everforest").put("accent", "custom:#22C55E").put("skin_etag", "v9"),
                ) as OnboardingServerRequest.ThemeApply
            assertEquals("everforest", apply.presetId)
            assertEquals("v9", apply.skinEtag)

            // Explicit JSON null values must decode to Kotlin null, never literal "null".
            val nullApply =
                parseOnboardingServerRequest(
                    "theme.apply",
                    JSONObject(
                        """{"preset_id": "nous", "accent": null, "skin_etag": null}""",
                    ),
                ) as OnboardingServerRequest.ThemeApply
            assertEquals("nous", nullApply.presetId)
            assertNull(nullApply.accent)
            assertNull(nullApply.skinEtag)
        }

    @Test
    fun parseRemoteStateAndRpcParamsMatchLiveV108WireContract() =
        runBlocking {
            // Exact live Hermes v1.0.8 onboarding.state response with explicit JSON nulls.
            val liveIdle =
                OnboardingRpcClient.parseRemoteState(
                    JSONObject(
                        """{"run": false, "eligible": false, "session_id": null, "run_id": null}""",
                    ),
                )
            assertFalse(liveIdle.runDue)
            assertFalse(liveIdle.eligible)
            assertTrue(liveIdle.completed)
            assertFalse(liveIdle.skipped)
            assertNull(liveIdle.sessionId)
            assertNull(liveIdle.activeRunId)
            assertNull(liveIdle.currentBeat)
            assertNull(liveIdle.selectedThemeId)
            assertNull(liveIdle.selectedAccent)

            // Active live v1.0.8 onboarding chat session.
            val liveActive =
                OnboardingRpcClient.parseRemoteState(
                    JSONObject(
                        """{"run": true, "eligible": true, """ +
                            """"session_id": "sess-1", "run_id": "run-1"}""",
                    ),
                )
            assertTrue(liveActive.runDue)
            assertTrue(liveActive.eligible)
            assertFalse(liveActive.completed)
            assertEquals("sess-1", liveActive.sessionId)
            assertEquals("run-1", liveActive.activeRunId)

            // Sessionless live v1.0.8 guide progress.
            val liveSessionless =
                OnboardingRpcClient.parseRemoteState(
                    JSONObject(
                        """{"run": true, "eligible": true, "step": "model", "started": true}""",
                    ),
                )
            assertTrue(liveSessionless.runDue)
            assertTrue(liveSessionless.started)
            assertFalse(liveSessionless.completed)
            assertEquals(OnboardingStep.PROVIDER_SETUP.id, liveSessionless.currentBeat)

            // Sessionless default step before start must not force a mid-flow beat.
            val liveSessionlessDone =
                OnboardingRpcClient.parseRemoteState(
                    JSONObject(
                        """{"run": false, "eligible": false, """ +
                            """"step": "preferences", "started": false}""",
                    ),
                )
            assertTrue(liveSessionlessDone.completed)
            assertNull(liveSessionlessDone.currentBeat)

            // Verify RPC request payloads never emit extra="forbid" keys rejected by v1.0.8.
            val sent = mutableListOf<Pair<String, JSONObject>>()
            val client =
                OnboardingRpcClient(
                    transport =
                        OnboardingGatewayTransport { method, params ->
                            sent.add(method to params)
                            when (method) {
                                "onboarding.start" ->
                                    JSONObject(
                                        """{"session_id": "s-9", "stored_session_id": "s-9", """ +
                                            """"resumed": false, "run_id": "r-9"}""",
                                    )
                                "onboarding.skip" -> JSONObject("""{"skipped": true}""")
                                else ->
                                    JSONObject(
                                        """{"run": false, "eligible": false, """ +
                                            """"session_id": null, "run_id": null}""",
                                    )
                            }
                        },
                )
            val started = client.start(OnboardingConnectionChoice.SELF_HOSTED, locale = "zh-CN")
            assertEquals("s-9", started.sessionId)
            assertEquals("r-9", started.activeRunId)
            assertFalse(started.resumed)
            assertEquals("remote", sent[0].second.getString("facts_source"))
            assertEquals("zh-CN", sent[0].second.getString("locale"))
            assertFalse(sent[0].second.has("connection_mode"))

            client.setRun("r-9", OnboardingStep.PROVIDER_SETUP)
            assertTrue(sent[1].second.getBoolean("run"))
            assertEquals("model", sent[1].second.getString("step"))
            assertTrue(sent[1].second.getBoolean("sessionless"))
            assertFalse(sent[1].second.has("run_id"))
            assertFalse(sent[1].second.has("beat"))

            val skipped = client.skip(sessionId = "s-9")
            assertTrue(skipped.skipped)
            assertEquals("onboarding.skip", sent[2].first)
            assertEquals("s-9", sent[2].second.getString("session_id"))
            assertFalse(sent[2].second.has("reason"))

            // Calling skip() without a sessionId delegates to sessionless onboarding.set_run
            // instead of calling onboarding.skip({}) (which fails with 4001 missing session_id).
            val defaultSkipped = client.skip()
            assertTrue(defaultSkipped.completed)
            assertEquals("onboarding.set_run", sent[3].first)
            assertFalse(sent[3].second.getBoolean("run"))
            assertTrue(sent[3].second.getBoolean("sessionless"))

            val blankSkipped = client.skip(sessionId = "   ")
            assertTrue(blankSkipped.completed)
            assertEquals("onboarding.set_run", sent[4].first)
            assertFalse(sent[4].second.getBoolean("run"))
            assertTrue(sent[4].second.getBoolean("sessionless"))

            val sessionlessSkipped = client.markSkippedSessionless()
            assertTrue(sessionlessSkipped.completed)
            assertEquals("onboarding.set_run", sent[5].first)
            assertFalse(sent[5].second.getBoolean("run"))
            assertTrue(sent[5].second.getBoolean("sessionless"))
        }

    private class InMemoryOnboardingPrefs : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removals = mutableSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { if (key != null) pending[key] = values }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?) = apply { if (key != null) removals.add(key) }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    if (cleared) data.clear()
                    removals.forEach(data::remove)
                    data.putAll(pending)
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
