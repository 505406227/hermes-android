package app.hermes.android

import android.content.SharedPreferences
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTest {
    @Test
    fun unknownNetworkStateAllowsManualReadsAndEachServiceIssueHasARecovery() {
        assertNull(guidanceReadProblem(null))
        val messages = ServiceIssue.entries.map { requireNotNull(guidanceReadProblem(it)) }
        assertEquals(ServiceIssue.entries.size, messages.distinct().size)
        assertTrue(messages.all { it.contains("。") })
    }

    @Test
    fun repeatedUpgradesPreservePersonalDecisionsAndDoNotRearmSeenCues() {
        val prefs = InMemoryOnboardingPrefs()
        val original =
            JSONObject()
                .put("selectedAgentName", "研究")
                .put("currentStep", "first_agent")
                .put("skipped", true)
                .put("seenCueIds", org.json.JSONArray().put("tip_unread_drag"))
                .put("dismissedCueIds", org.json.JSONArray().put("tip_right_drawer"))
                .put("lastSeenVersionCode", 47)
        prefs.edit().putString("onboarding_state_v1:upgrade", original.toString()).apply()
        for (code in listOf(48, 108, 107, 109)) {
            val store = OnboardingStore(prefs, "upgrade")
            assertFalse(store.tryShow(GuidanceCue.Activity, 1_000L))
            assertFalse(store.tryShow(GuidanceCue.Unread, 1_000L))
            store.markWhatsNewSeen(code)
        }
        val reloaded = OnboardingStore(prefs, "upgrade")
        assertEquals(109, reloaded.state.value.lastSeenVersionCode)
        val stored = JSONObject(requireNotNull(prefs.getString("onboarding_state_v1:upgrade", null)))
        assertTrue(stored.getBoolean("skipped"))
        assertEquals("研究", stored.getString("selectedAgentName"))
        assertEquals("first_agent", stored.getString("currentStep"))
        assertFalse(stored.has("replaying"))
    }

    @Test
    fun paletteChoiceDoesNotResetExistingStyleOrReadingSettings() {
        val pack =
            HermesThemePackSpec(
                themeMode = HermesThemeMode.Dark,
                reduceMotion = true,
                botBubbleEnabled = true,
                fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                density = HermesDensity.Compact,
            )
        val updated = pack.withThemePack(HermesThemePack.Paper)
        assertEquals(HermesThemePack.Paper, updated.themePack)
        assertEquals(pack.readingSize, updated.readingSize)
        assertEquals(pack.density, updated.density)
        assertEquals(pack.themeMode, updated.themeMode)
        assertEquals(pack.fontFamilyMode, updated.fontFamilyMode)
        assertTrue(updated.botBubbleEnabled)
        assertTrue(updated.reduceMotion)
    }

    @Test
    fun foregroundWindowsShareGrantsButNeverMixAccountsInstancesOrExplicitDecisions() {
        val prefs = InMemoryOnboardingPrefs()
        val a = OnboardingStore(prefs, "site-a:user-1")
        val secondWindow = OnboardingStore(prefs, "site-a:user-1")
        val otherAccount = OnboardingStore(prefs, "site-a:user-2")
        val otherInstance = OnboardingStore(prefs, "site-b:user-1")
        assertTrue(a.tryShow(GuidanceCue.Unread, 100L))
        assertFalse(secondWindow.tryShow(GuidanceCue.Unread, 100L))
        assertFalse(secondWindow.tryShow(GuidanceCue.Activity, 100L + 86_399_999L))
        assertTrue(otherAccount.tryShow(GuidanceCue.Activity, 100L))
        assertTrue(otherInstance.tryShow(GuidanceCue.Unread, 100L))
        assertFalse(a.tryShow(GuidanceCue.Activity, 50L))
        assertTrue(secondWindow.tryShow(GuidanceCue.Activity, 100L + 86_400_000L))
        a.dismiss(GuidanceCue.Unread)
        secondWindow.mastered(GuidanceCue.Activity)
        a.setHintsEnabled(false)
        secondWindow.markWhatsNewSeen(109)
        val reloaded = OnboardingStore(prefs, "site-a:user-1")
        val stored = reloaded.state.value
        assertFalse(stored.hintsEnabled)
        assertEquals(setOf(GuidanceCue.Unread.id, GuidanceCue.Activity.id), stored.seenCueIds)
        assertEquals(setOf(GuidanceCue.Unread.id), stored.dismissedCueIds)
        assertEquals(setOf(GuidanceCue.Activity.id), stored.masteredCueIds)
        assertTrue(otherAccount.state.value.hintsEnabled)
        reloaded.setHintsEnabled(true)
        assertFalse(reloaded.tryShow(GuidanceCue.Unread, 1_000_000_000L))
        assertFalse(reloaded.tryShow(GuidanceCue.Activity, 1_000_000_000L))
    }

    @Test
    fun expertActionsAndOptOutSuppressHintsWithoutFabricatingViewsOrDismissals() {
        val prefs = InMemoryOnboardingPrefs()
        val store = OnboardingStore(prefs, "site")
        store.mastered(GuidanceCue.Activity)
        store.setHintsEnabled(false)
        val reloaded = OnboardingStore(prefs, "site")
        assertFalse(reloaded.tryShow(GuidanceCue.Unread, 100L))
        reloaded.setHintsEnabled(true)
        assertFalse(reloaded.tryShow(GuidanceCue.Activity, 100L))
        assertTrue(
            reloaded.state.value.seenCueIds
                .isEmpty(),
        )
        assertTrue(
            reloaded.state.value.dismissedCueIds
                .isEmpty(),
        )
        assertTrue(reloaded.tryShow(GuidanceCue.Unread, 100L))
    }

    @Test
    fun onlyConsecutiveFailuresOnTheSameControlWithinTheWindowCount() {
        val first = Any()
        val second = Any()
        val attempts = BlockedGesture()
        assertFalse(attempts.record(first, 100L))
        attempts.touch()
        assertFalse(attempts.record(second, 200L))
        attempts.touch()
        attempts.touch()
        assertFalse(attempts.record(second, 300L))
        attempts.touch()
        assertFalse(attempts.record(second, 13_000L))
        attempts.touch()
        assertTrue(attempts.record(second, 13_100L))
        attempts.touch()
        assertFalse(attempts.record(second, 13_200L))
        attempts.forget(second)
        attempts.touch()
        assertFalse(attempts.record(second, 13_300L))
        attempts.reset()
        assertFalse(attempts.record(second, 13_400L))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aLongWaitDoesNothingAndAQuietPeriodOnlyFollowsTwoRealFailures() =
        runTest {
            val store = OnboardingStore(InMemoryOnboardingPrefs(), "site")
            val host = GuidanceHost(store, { true }, { testScheduler.currentTime }, { 100L })
            val target = GuidanceTarget(host, GuidanceCue.Unread)
            host.setAvailable(true)
            advanceTimeBy(300_000L)
            assertNull(host.pending)
            host.touch()
            target.missed()
            advanceTimeBy(600)
            assertNull(host.pending)
            host.touch()
            target.missed()
            assertEquals(target, host.pending)
            launch { host.display(target) }
            advanceTimeBy(1_299)
            assertEquals(GuidanceStage.Quiet, target.stage)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(GuidanceStage.Accent, target.stage)
            advanceTimeBy(750)
            runCurrent()
            assertEquals(GuidanceStage.Hint, target.stage)
            host.touch()
            assertEquals(GuidanceStage.Quiet, target.stage)
            assertNull(host.pending)
            assertTrue(
                store.state.value.dismissedCueIds
                    .isEmpty(),
            )
            assertTrue(
                store.state.value.masteredCueIds
                    .isEmpty(),
            )
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationPermissionLossAndBusinessProgressInvalidateBothStepsWithoutResume() =
        runTest {
            for (event in listOf("cancel", "background", "permission", "done", "switch")) {
                val store = OnboardingStore(InMemoryOnboardingPrefs(), event)
                var allowed = true
                val host = GuidanceHost(store, { allowed }, { testScheduler.currentTime }, { 100L })
                val target = GuidanceTarget(host, GuidanceCue.Activity)
                host.setAvailable(true)
                host.touch()
                target.missed()
                advanceTimeBy(300)
                host.touch()
                target.missed()
                launch { host.display(target) }
                advanceTimeBy(500)
                when (event) {
                    "cancel" -> target.cancel()
                    "background" -> host.setAvailable(false)
                    "permission" -> allowed = false
                    "done" -> target.mastered()
                    else -> store.setHintsEnabled(false)
                }
                advanceTimeBy(4_000)
                host.setAvailable(true)
                allowed = true
                store.setHintsEnabled(true)
                advanceTimeBy(4_000)
                assertNull(event, host.pending)
                assertTrue(
                    event,
                    store.state.value.seenCueIds
                        .isEmpty(),
                )
                assertEquals(event == "done", GuidanceCue.Activity.id in store.state.value.masteredCueIds)
                assertEquals(GuidanceStage.Quiet, target.stage)
            }
        }

    @Test
    fun examplesCanOnlyTargetTheOriginalEmptyWritableDraft() {
        val session = SessionState("A").apply { botProfile = "rose" }
        val destination = ExampleDestination(session, 3, "rose", 8L)
        assertNull(destination.rejection(session, 3, "rose", 8L, true))
        assertNotNull(destination.rejection(SessionState("A"), 3, "rose", 8L, true))
        assertNotNull(destination.rejection(session, 4, "rose", 8L, true))
        assertNotNull(destination.rejection(session, 3, "other", 8L, true))
        assertNotNull(destination.rejection(session, 3, "rose", 9L, true))
        assertNotNull(destination.rejection(session, 3, "rose", null, true))
        assertNotNull(destination.rejection(session, 3, "rose", 8L, false))
        session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
        assertNotNull(destination.rejection(session, 3, "rose", 8L, true))
        session.writePolicy = SessionWritePolicy.Writable
        session.input = "保留内容"
        assertNotNull(destination.rejection(session, 3, "rose", 8L, true))
        assertEquals("保留内容", session.input)
        session.input = ""
        session.holdForAccessLoss()
        assertNotNull(destination.rejection(session, 3, "rose", 8L, true))
    }

    @Test
    fun localActivitySuppressesGuidanceDuringEditingLoadingAndErrors() {
        val session = SessionState("guide")
        assertTrue(session.allowsGuidance())
        session.input = "正在编辑"
        assertFalse(session.allowsGuidance())
        session.input = ""
        session.loadingMore = true
        assertFalse(session.allowsGuidance())
        session.loadingMore = false
        session.historyError = "连接失败"
        assertFalse(session.allowsGuidance())
        session.historyError = null
        session.approvalBusy = "decision"
        assertFalse(session.allowsGuidance())
        session.approvalBusy = null
        session.groupSending = true
        assertFalse(session.allowsGuidance())
    }

    @Test
    fun rpcClientReadsWithoutRetiringExistingGuideAndSendsOnlyDocumentedParameters() =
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
                                        .put("theme_id", "paper")
                                "onboarding.skip" -> JSONObject().put("completed", false).put("skipped", true)
                                else -> JSONObject().put("completed", false).put("skipped", false).put("run_id", "ws-run-1")
                            }
                        },
                )
            val wsState = wsClient.fetchState()
            assertEquals(0, wsCalls.single().second.length())
            assertEquals("ws-run-1", wsState.activeRunId)
            assertEquals("paper", wsState.selectedThemeId)
            wsClient.start(OnboardingFactsSource.Local)
            wsClient.setRun(true, OnboardingStep.Preferences)
            assertTrue(wsClient.skip(sessionId = "ws-sess-1").skipped)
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
                            .setBody(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", "1")
                                    .put("result", result)
                                    .toString(),
                            ),
                    )
                }
                enqueueResult(
                    JSONObject()
                        .put("completed", false)
                        .put("skipped", false)
                        .put("run_id", "run-123")
                        .put("current_beat", "basic_preferences")
                        .put("theme_id", "paper")
                        .put("accent", "preset:cyan"),
                )
                enqueueResult(JSONObject().put("completed", false).put("skipped", false).put("run_id", "run-123"))
                enqueueResult(
                    JSONObject()
                        .put("completed", false)
                        .put("skipped", false)
                        .put("run_id", "run-123")
                        .put("current_beat", "first_agent"),
                )
                enqueueResult(JSONObject().put("completed", false).put("skipped", true))

                val client =
                    OnboardingRpcClient.forHttp(
                        endpoint = server.url("/api/rpc"),
                        authHeader = { "Bearer synthetic-token" },
                    )
                val fetched = client.fetchState()
                assertEquals("run-123", fetched.activeRunId)
                assertEquals("basic_preferences", fetched.currentBeat)
                assertEquals("paper", fetched.selectedThemeId)

                client.start(OnboardingFactsSource.Remote)
                client.setRun(true, OnboardingStep.Preferences)
                val skipped = client.skip(sessionId = "sess-123")
                assertTrue(skipped.skipped)

                val methods = List(4) { JSONObject(server.takeRequest().body.readUtf8()).getString("method") }
                assertEquals(listOf("onboarding.state", "onboarding.start", "onboarding.set_run", "onboarding.skip"), methods)
            } finally {
                server.shutdown()
            }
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
            assertEquals(OnboardingStep.Model.id, liveSessionless.currentBeat)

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
            val started = client.start(OnboardingFactsSource.Remote, locale = "zh-CN")
            assertEquals("s-9", started.sessionId)
            assertEquals("r-9", started.activeRunId)
            assertFalse(started.resumed)
            assertEquals("remote", sent[0].second.getString("facts_source"))
            assertEquals("zh-CN", sent[0].second.getString("locale"))
            assertFalse(sent[0].second.has("connection_mode"))

            client.setRun(true, OnboardingStep.Model)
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

    @Test
    fun damagedGuideDataKeepsHintsOffUntilAnExplicitChoiceWithoutAffectingOtherAccounts() {
        val prefs = InMemoryOnboardingPrefs()
        val key = "onboarding_state_v1:damaged"
        val raw = "{invalid"
        prefs.edit().putString(key, raw).apply()
        val damaged = OnboardingStore(prefs, "damaged")
        assertFalse(damaged.state.value.hintsEnabled)
        assertFalse(damaged.tryShow(GuidanceCue.Unread, 1_000L))
        damaged.mastered(GuidanceCue.Activity)
        damaged.markWhatsNewSeen(19)
        assertEquals(raw, prefs.getString(key, null))
        val other = OnboardingStore(prefs, "other")
        assertTrue(other.tryShow(GuidanceCue.Unread, 1_000L))
        damaged.setHintsEnabled(true)
        val reopened = OnboardingStore(prefs, "damaged")
        assertTrue(reopened.state.value.hintsEnabled)
        assertEquals(19, reopened.state.value.lastSeenVersionCode)
        assertFalse(reopened.tryShow(GuidanceCue.Activity, 1_000L))
        assertTrue(reopened.tryShow(GuidanceCue.Unread, 1_000L))
    }

    @Test
    fun unreadableHintFlagDoesNotSilentlyOptInOrDiscardFutureFields() {
        val prefs = InMemoryOnboardingPrefs()
        val key = "onboarding_state_v1:future"
        val progress = JSONObject().put("hintsEnabled", "ask-later").put("newField", 13)
        prefs.edit().putString(key, progress.toString()).apply()
        val future = OnboardingStore(prefs, "future")
        assertFalse(future.state.value.hintsEnabled)
        assertFalse(future.tryShow(GuidanceCue.Unread, 1_000L))
        assertEquals(progress.toString(), prefs.getString(key, null))
        future.markWhatsNewSeen(19)
        assertEquals("ask-later", JSONObject(requireNotNull(prefs.getString(key, null))).getString("hintsEnabled"))
        future.setHintsEnabled(true)
        assertTrue(future.tryShow(GuidanceCue.Unread, 1_000L))
        assertEquals(13, JSONObject(requireNotNull(prefs.getString(key, null))).getInt("newField"))
        for (invalid in listOf("true", "TRUE", "false", 1, JSONObject.NULL)) {
            val broken = JSONObject().put("hintsEnabled", invalid).toString()
            prefs.edit().putString(key, broken).apply()
            assertFalse(OnboardingStore(prefs, "future").state.value.hintsEnabled)
            assertEquals(broken, prefs.getString(key, null))
        }
        assertTrue(OnboardingStore(prefs, "never-opened").state.value.hintsEnabled)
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
