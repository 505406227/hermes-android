package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class SystemIntegrationExtrasTest {
    private val pkg = "app.hermes.android"

    // -------------------------------------------------------------------------
    // 1. SystemPermissionRouter & ON_RESUME Auto-Recheck
    // -------------------------------------------------------------------------

    @Test
    fun permissionRouterBuildsDirectSubpageIntentsWithExactTtsAllFilesAndFallbackOrder() {
        val ttsPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.TTS_SETTINGS),
            )
        assertEquals(SystemPermissionRouter.ACTION_TTS_SETTINGS, ttsPlan.primary.action)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, ttsPlan.candidates[1].action)
        assertEquals(Settings.ACTION_SETTINGS, ttsPlan.candidates[2].action)

        val allFilesPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.ALL_FILES_ACCESS),
            )
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, allFilesPlan.primary.action)
        assertEquals("package:$pkg", allFilesPlan.primary.dataUri)
        assertEquals(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION, allFilesPlan.candidates[1].action)
        assertTrue(allFilesPlan.candidates.last().isAppDetailsFallback)

        val channelPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(
                    destination = SystemPermissionDestination.NOTIFICATION_CHANNEL,
                    channelId = "hermes_results",
                ),
            )
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, channelPlan.primary.action)
        assertEquals(pkg, channelPlan.primary.stringExtras[Settings.EXTRA_APP_PACKAGE])
        assertEquals("hermes_results", channelPlan.primary.stringExtras[Settings.EXTRA_CHANNEL_ID])
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, channelPlan.candidates[1].action)

        val healthPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
            )
        assertEquals(SystemPermissionRouter.ACTION_MANAGE_HEALTH_PERMISSIONS, healthPlan.primary.action)
        assertEquals(pkg, healthPlan.primary.stringExtras[Intent.EXTRA_PACKAGE_NAME])
        assertEquals(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS, healthPlan.candidates[1].action)

        val connectedAppsPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS),
            )
        assertEquals(SystemPermissionRouter.ACTION_MANAGE_HEALTH_PERMISSIONS, connectedAppsPlan.primary.action)
        assertFalse(Intent.EXTRA_PACKAGE_NAME in connectedAppsPlan.primary.stringExtras)
        assertEquals(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS, connectedAppsPlan.candidates[1].action)
        assertEquals(SystemPermissionRouter.ACTION_MANAGE_HEALTH_DATA, connectedAppsPlan.candidates[2].action)
        assertTrue(connectedAppsPlan.candidates.last().isAppDetailsFallback)

        val exactAlarmPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.EXACT_ALARM),
            )
        assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, exactAlarmPlan.primary.action)
        assertEquals("package:$pkg", exactAlarmPlan.primary.dataUri)

        val overlayPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.OVERLAY),
            )
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, overlayPlan.primary.action)
        assertEquals("package:$pkg", overlayPlan.primary.dataUri)

        val unknownSourcesPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.UNKNOWN_APP_SOURCES),
            )
        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, unknownSourcesPlan.primary.action)

        val accessibilityPlan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(
                    destination = SystemPermissionDestination.ACCESSIBILITY,
                    accessibilityComponent = "$pkg/.PhoneAssistService",
                ),
            )
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, accessibilityPlan.primary.action)
        assertEquals(
            "$pkg/.PhoneAssistService",
            accessibilityPlan.primary.stringExtras[SystemPermissionRouter.EXTRA_ACCESSIBILITY_FRAGMENT_ARG_KEY],
        )
    }

    @Test
    fun permissionReturnCoordinatorAutoRechecksOnResumeAndIgnoresStickyInitialResume() {
        val backingStatus =
            mutableMapOf(
                SystemPermissionDestination.ALL_FILES_ACCESS to SystemPermissionStatus.DENIED,
                SystemPermissionDestination.OVERLAY to SystemPermissionStatus.GRANTED,
                SystemPermissionDestination.TTS_SETTINGS to SystemPermissionStatus.MANUAL_VERIFICATION_ONLY,
            )
        val probe =
            object : SystemPermissionProbe {
                override fun check(request: SystemPermissionRequest): SystemPermissionStatus =
                    backingStatus[request.destination] ?: SystemPermissionStatus.DENIED
            }
        val launchedPlans = mutableListOf<SystemPermissionIntentPlan>()
        val launcher =
            object : SystemPermissionLauncher {
                override fun launch(plan: SystemPermissionIntentPlan): SystemPermissionLaunchResult {
                    launchedPlans += plan
                    return SystemPermissionLaunchResult.Launched(
                        destination = plan.destination,
                        matchedSpec = plan.primary,
                        usedFallback = false,
                    )
                }
            }
        val coordinator = SystemPermissionReturnCoordinator(pkg, probe, launcher)
        val allFilesReq = SystemPermissionRequest(SystemPermissionDestination.ALL_FILES_ACCESS)

        // Sticky ON_RESUME before any launch produces no outcome
        assertNull(coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME))

        val launch = coordinator.launch(allFilesReq)
        assertTrue(launch is SystemPermissionLaunchResult.Launched)
        assertEquals(1, launchedPlans.size)

        // Sticky ON_RESUME without intervening ON_PAUSE does not consume pending launch
        assertNull(coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME))

        // Real round-trip: ON_PAUSE -> user grants permission -> ON_RESUME
        assertNull(coordinator.onLifecycleEvent(Lifecycle.Event.ON_PAUSE))
        backingStatus[SystemPermissionDestination.ALL_FILES_ACCESS] = SystemPermissionStatus.GRANTED
        val grantedOutcome = coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(
            SystemPermissionReturnOutcome.GrantedNow(SystemPermissionDestination.ALL_FILES_ACCESS),
            grantedOutcome,
        )
        assertEquals(
            SystemPermissionStatus.GRANTED,
            coordinator.statuses.value[SystemPermissionDestination.ALL_FILES_ACCESS],
        )

        // Revocation round-trip: GRANTED -> DENIED emits RevokedNow
        val overlayReq = SystemPermissionRequest(SystemPermissionDestination.OVERLAY)
        coordinator.launch(overlayReq)
        coordinator.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        backingStatus[SystemPermissionDestination.OVERLAY] = SystemPermissionStatus.DENIED
        assertEquals(
            SystemPermissionReturnOutcome.RevokedNow(SystemPermissionDestination.OVERLAY),
            coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME),
        )

        // Cancelled pending launch emits no stale outcome
        coordinator.launch(SystemPermissionRequest(SystemPermissionDestination.TTS_SETTINGS))
        coordinator.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        coordinator.cancelPending()
        assertNull(coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME))
    }

    @Test
    fun directLaunchFallsBackOnlyOnActivityNotFoundOrSecurityException() {
        val plan =
            SystemPermissionRouter.planIntents(
                pkg,
                SystemPermissionRequest(SystemPermissionDestination.TTS_SETTINGS),
            )
        val attempted = mutableListOf<String>()
        val result =
            launchPermissionPlanWithFallback(plan) { spec ->
                attempted += spec.action
                if (spec.action == SystemPermissionRouter.ACTION_TTS_SETTINGS) {
                    throw ActivityNotFoundException("no tts activity")
                }
            }
        assertTrue(result is SystemPermissionLaunchResult.Launched)
        val launched = result as SystemPermissionLaunchResult.Launched
        assertTrue(launched.usedFallback)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, launched.matchedSpec.action)
        assertEquals(
            listOf(SystemPermissionRouter.ACTION_TTS_SETTINGS, Settings.ACTION_ACCESSIBILITY_SETTINGS),
            attempted,
        )

        val allDenied =
            launchPermissionPlanWithFallback(plan) {
                throw SecurityException("denied")
            }
        assertTrue(allDenied is SystemPermissionLaunchResult.Failed)
    }

    // -------------------------------------------------------------------------
    // 2. AgentProgressNotification & Relay GET /v1/activity
    // -------------------------------------------------------------------------

    @Test
    fun relayLiveActivityClientFetchesParsesHandles401403OversizedAndEnforcesHttps() =
        runBlocking {
            val server = MockWebServer()
            server.start()
            try {
                val client = RelayLiveActivityClient()

                // Reject plain HTTP on non-loopback host before network call
                val rejectedHttp =
                    client.fetchActivity(
                        relayBaseUrl = "http://relay.example.com".toHttpUrl(),
                        deviceToken = "token_1234567890abcdef1234567890abcdef",
                    )
                assertTrue(rejectedHttp is RelayLiveActivityFetchResult.Failure)

                // Happy path matching relay/ledger.py exact response shape
                val body =
                    """
                    {
                      "v": 1,
                      "now": 1766380000,
                      "activities": [
                        {
                          "v": 1,
                          "source": "mac-studio",
                          "profile_key": "default",
                          "seq": 12,
                          "updated": 1766379995,
                          "expires": 1766380300,
                          "ttl_seconds": 300,
                          "agents": [
                            {
                              "session_key": "sess-alpha",
                              "started_at": 1766379900,
                              "tool_calls": 4,
                              "attention": "审批写入日历",
                              "status": "tool"
                            }
                          ]
                        }
                      ]
                    }
                    """.trimIndent()
                server.enqueue(MockResponse().setResponseCode(200).setBody(body))

                val ok =
                    client.fetchActivity(
                        relayBaseUrl = server.url("/"),
                        deviceToken = "tok_abcdef1234567890abcdef1234567890",
                        deviceId = "dev1",
                        profileKey = "default",
                    )
                val req = server.takeRequest()
                assertEquals("Bearer tok_abcdef1234567890abcdef1234567890", req.getHeader("Authorization"))
                assertEquals("/v1/activity?device=dev1&profile_key=default", req.path)
                assertTrue(ok is RelayLiveActivityFetchResult.Success)
                val envelope = (ok as RelayLiveActivityFetchResult.Success).envelope
                assertEquals(1, envelope.activities.size)
                val agent =
                    envelope.activities
                        .single()
                        .agents
                        .single()
                assertEquals(AgentLiveStage.TOOL, agent.status)
                assertEquals(4, agent.toolCalls)
                assertTrue(agent.attentionNeeded)
                assertEquals("审批写入日历", agent.attentionLabel)

                // 401 -> Unauthorized, 403 -> Revoked
                server.enqueue(MockResponse().setResponseCode(401))
                assertTrue(
                    client.fetchActivity(server.url("/"), "tok_abcdef1234567890abcdef1234567890")
                        is RelayLiveActivityFetchResult.Unauthorized,
                )
                server.enqueue(MockResponse().setResponseCode(403))
                assertTrue(
                    client.fetchActivity(server.url("/"), "tok_abcdef1234567890abcdef1234567890")
                        is RelayLiveActivityFetchResult.Revoked,
                )

                // >32 KiB body rejected safely
                server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(40_000)))
                assertTrue(
                    client.fetchActivity(server.url("/"), "tok_abcdef1234567890abcdef1234567890")
                        is RelayLiveActivityFetchResult.Failure,
                )
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun agentProgressProjectorMergesLocalAndRelayHonorsMonotonicSeqTtlAndApi34VsApi36Modes() {
        var nowSec = 1_766_380_000L
        val projector = AgentProgressProjector(nowEpochSecProvider = { nowSec })

        val relaySeq10 =
            RelayLiveActivityEnvelope(
                version = 1,
                serverNowEpochSec = nowSec,
                activities =
                    listOf(
                        RelayLiveActivitySnapshot(
                            version = 1,
                            source = "host-1",
                            profileKey = "default",
                            seq = 10L,
                            updatedEpochSec = nowSec,
                            expiresEpochSec = nowSec + 120L,
                            ttlSeconds = 120,
                            agents =
                                listOf(
                                    RelayLiveActivityAgent(
                                        sessionKey = "sess-remote",
                                        profileKey = "default",
                                        startedAtEpochSec = nowSec - 10L,
                                        toolCalls = 3,
                                        status = AgentLiveStage.TOOL,
                                        attentionNeeded = false,
                                    ),
                                ),
                        ),
                    ),
            )
        projector.ingestRelayEnvelope(
            relaySeq10,
            serverOrigin = "https://hermes.test/",
            accountId = "acct-1",
            nowEpochSec = nowSec,
        )

        // Stale lower seq=9 from the same source must NOT overwrite seq=10
        val staleSeq9 =
            relaySeq10.copy(
                activities =
                    listOf(
                        relaySeq10.activities.single().copy(
                            seq = 9L,
                            agents =
                                listOf(
                                    RelayLiveActivityAgent(
                                        sessionKey = "sess-remote",
                                        profileKey = "default",
                                        startedAtEpochSec = nowSec - 20L,
                                        toolCalls = 1,
                                        status = AgentLiveStage.THINKING,
                                        attentionNeeded = false,
                                    ),
                                ),
                        ),
                    ),
            )
        projector.ingestRelayEnvelope(
            staleSeq9,
            serverOrigin = "https://hermes.test",
            accountId = "acct-1",
            nowEpochSec = nowSec,
        )

        // Switching to a different account or server MUST NOT leak acct-1's relay snapshot
        assertNull(
            projector.project(
                localRuns = emptyList(),
                allowedProfiles = setOf("default"),
                activeServerOrigin = "https://hermes.test",
                activeAccountId = "acct-2",
                apiLevel = 34,
                nowEpochSec = nowSec,
            ),
        )
        assertNull(
            projector.project(
                localRuns = emptyList(),
                allowedProfiles = setOf("default"),
                activeServerOrigin = "https://other.test",
                activeAccountId = "acct-1",
                apiLevel = 34,
                nowEpochSec = nowSec,
            ),
        )

        // Local active run + relay run combined on API 34 (baseline) vs API 36 (ProgressStyle Live Updates)
        val localRun =
            LocalAgentRunProgress(
                serverOrigin = "https://hermes.test",
                accountId = "acct-1",
                profileKey = "default",
                agentDisplayName = "Hermes",
                sessionKey = "sess-local",
                stage = AgentLiveStage.WRITING,
                toolCalls = 2,
                progressPercent = 80,
                stoppable = true,
            )

        val api34Spec =
            projector.project(
                localRuns = listOf(localRun),
                allowedProfiles = setOf("default"),
                activeServerOrigin = "https://hermes.test",
                activeAccountId = "acct-1",
                apiLevel = 34,
                nowEpochSec = nowSec,
            )
        assertNotNull(api34Spec)
        assertEquals(2, api34Spec!!.activeCount)
        assertEquals(5, api34Spec.totalToolCalls)
        // Multiple active runs (local + relay) must suppress stop so the client never guesses a task.
        assertFalse(api34Spec.canStop)
        assertFalse(api34Spec.useApi36ProgressStyle)
        assertFalse(api34Spec.requestPromotedLiveUpdate)

        val api36Spec =
            projector.project(
                localRuns = listOf(localRun),
                allowedProfiles = setOf("default"),
                activeServerOrigin = "https://hermes.test",
                activeAccountId = "acct-1",
                apiLevel = 36,
                enablePromotedLiveUpdates = true,
                nowEpochSec = nowSec,
            )
        assertNotNull(api36Spec)
        assertTrue(api36Spec!!.useApi36ProgressStyle)
        assertTrue(api36Spec.requestPromotedLiveUpdate)
        // Relay snapshot leads (earlier startedAtEpochSec) with no explicit progress -> indeterminate, no fake segments.
        assertNull(api36Spec.progressPercent)
        assertTrue(api36Spec.indeterminate)
        assertTrue(api36Spec.showProgress)
        assertTrue(api36Spec.segments.isEmpty())
        assertTrue(api36Spec.shortCriticalText.length <= 20)

        // Explicitly IDLE local state for "sess-remote" suppresses stale relay snapshot immediately
        val localIdle = localRun.copy(sessionKey = "sess-remote", stage = AgentLiveStage.IDLE, stoppable = false)
        assertNull(
            projector.project(
                localRuns = listOf(localIdle),
                allowedProfiles = setOf("default"),
                activeServerOrigin = "https://hermes.test",
                activeAccountId = "acct-1",
                apiLevel = 34,
                nowEpochSec = nowSec,
            ),
        )

        // After TTL expiry, relay snapshot is evicted cleanly -> null (dismisses notification)
        nowSec += 200L
        assertNull(projector.project(localRuns = emptyList(), apiLevel = 34, nowEpochSec = nowSec))
    }

    // -------------------------------------------------------------------------
    // 3. KeepAwakeController (Phone vs Remote Host Separation & Battery/Revoke Safety)
    // -------------------------------------------------------------------------

    @Test
    fun keepAwakeControllerBoundsPhoneWakeLockEnforcesBatteryAndRevocationGuardsAndSeparatesRemoteHost() =
        runBlocking {
            val backend = FakePhoneKeepAwakeBackend()
            val nowMs = 1_766_380_000_000L
            val serverAGate = CompletableDeferred<RemoteHostKeepAwakeState>()
            val remoteTransport =
                object : RemoteHostKeepAwakeTransport {
                    override suspend fun fetchStatus(serverOrigin: String): Result<RemoteHostKeepAwakeState> =
                        if (serverOrigin == "https://server-a.test") {
                            Result.success(serverAGate.await())
                        } else {
                            Result.success(
                                RemoteHostKeepAwakeState(
                                    serverOrigin = serverOrigin,
                                    hostLabel = "Server B",
                                    supported = true,
                                    active = true,
                                    mode = RemoteHostKeepAwakeMode.ACTIVE_RUNS_ONLY,
                                    updatedAtMs = nowMs,
                                ),
                            )
                        }

                    override suspend fun setMode(
                        serverOrigin: String,
                        mode: RemoteHostKeepAwakeMode,
                    ): Result<RemoteHostKeepAwakeState> =
                        Result.success(
                            RemoteHostKeepAwakeState(
                                serverOrigin = serverOrigin,
                                hostLabel = "Remote Host",
                                supported = true,
                                active = mode != RemoteHostKeepAwakeMode.DISABLED,
                                mode = mode,
                                updatedAtMs = nowMs,
                            ),
                        )
                }

            val controller =
                KeepAwakeController(
                    phoneBackend = backend,
                    remoteTransport = remoteTransport,
                    nowProvider = { nowMs },
                )

            // 1. Bounded timeout clamps excessive lease request to HARD_MAX_LEASE_MS (2h)
            controller.updatePhonePolicy(
                PhoneKeepAwakePolicy(
                    mode = PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING,
                    maxLeaseDurationMs = 24L * 3_600_000L,
                    minBatteryPercent = 15,
                ),
            )
            val started = controller.onRunStarted("run-1", nowMs = nowMs)
            assertTrue(started.cpuWakeLockHeld)
            assertEquals(PhoneKeepAwakePolicy.HARD_MAX_LEASE_MS, backend.lastAcquiredTimeoutMs)
            assertEquals(1, backend.acquireCount)
            assertFalse(started.keepScreenOnFlag)

            // 2. Low battery while discharging auto-releases wake-lock
            backend.battery = BatteryStatusSnapshot(percent = 12, isCharging = false, isPowerSaveMode = false)
            controller.onBatteryOrClockChanged(backend.battery, nowMs = nowMs + 5_000L)
            assertFalse(controller.state.value.phone.cpuWakeLockHeld)
            assertEquals(KeepAwakeReleaseReason.LOW_BATTERY, controller.state.value.phone.lastReleaseReason)
            assertEquals(1, backend.releaseCount)

            // 3. Charging at 12% allows wake-lock again for new run, and lease expiry releases it
            backend.battery = BatteryStatusSnapshot(percent = 12, isCharging = true, isPowerSaveMode = false)
            controller.onRunStarted("run-2", nowMs = nowMs + 10_000L)
            assertTrue(controller.state.value.phone.cpuWakeLockHeld)
            controller.onBatteryOrClockChanged(
                backend.battery,
                nowMs = nowMs + 10_000L + PhoneKeepAwakePolicy.HARD_MAX_LEASE_MS + 1L,
            )
            assertFalse(controller.state.value.phone.cpuWakeLockHeld)
            assertEquals(KeepAwakeReleaseReason.LEASE_EXPIRED, controller.state.value.phone.lastReleaseReason)

            // 4. Revocation immediately releases and blocks auto-reacquire on next run until explicit re-opt-in
            backend.battery = BatteryStatusSnapshot(percent = 80, isCharging = false, isPowerSaveMode = false)
            controller.onRunStarted("run-3", nowMs = nowMs)
            assertTrue(controller.state.value.phone.cpuWakeLockHeld)
            controller.onRevokedOrSignOut()
            assertFalse(controller.state.value.phone.cpuWakeLockHeld)
            assertEquals(KeepAwakeReleaseReason.REVOKED_OR_SIGNED_OUT, controller.state.value.phone.lastReleaseReason)

            val afterRevoke = controller.onRunStarted("run-4", nowMs = nowMs + 1_000L)
            assertFalse(afterRevoke.cpuWakeLockHeld)

            // 5. Remote host keep-awake is completely decoupled from phone wake-lock + guards slow responses
            val slowA = async { controller.refreshRemoteHostStatus("https://server-a.test") }
            controller.bindServer("https://server-b.test", "Server B")
            val stateB = controller.refreshRemoteHostStatus("https://server-b.test")
            assertEquals("https://server-b.test", stateB.serverOrigin)
            assertTrue(stateB.active)
            assertFalse(controller.state.value.phone.cpuWakeLockHeld) // Phone untouched!

            // Late response from Server A must NOT overwrite Server B
            serverAGate.complete(
                RemoteHostKeepAwakeState(
                    serverOrigin = "https://server-a.test",
                    hostLabel = "Server A",
                    supported = true,
                    active = false,
                    mode = RemoteHostKeepAwakeMode.DISABLED,
                ),
            )
            slowA.await()
            assertEquals("https://server-b.test", controller.state.value.remoteHost.serverOrigin)
            assertTrue(controller.state.value.remoteHost.active)

            // Setting remote host mode never touches phone wake-lock
            val setRes =
                controller.setRemoteHostMode(
                    "https://server-b.test",
                    RemoteHostKeepAwakeMode.ALWAYS_WHILE_GATEWAY_RUNNING,
                )
            assertTrue(setRes.isSuccess)
            assertEquals(
                RemoteHostKeepAwakeMode.ALWAYS_WHILE_GATEWAY_RUNNING,
                controller.state.value.remoteHost.mode,
            )
            assertFalse(controller.state.value.phone.cpuWakeLockHeld)
        }

    @Test
    fun keepAwakeControllerReleasesImmediatelyOnConcurrentRevocationToctou() {
        lateinit var controller: KeepAwakeController
        val backend =
            object : PhoneKeepAwakeBackend {
                var held = false
                var releaseCount = 0

                override fun acquirePartialCpuLock(timeoutMs: Long): Boolean {
                    held = true
                    // Simulate concurrent revocation arriving before acquire returns
                    controller.onRevokedOrSignOut()
                    return true
                }

                override fun releasePartialCpuLock() {
                    held = false
                    releaseCount++
                }

                override fun readBatteryStatus(): BatteryStatusSnapshot =
                    BatteryStatusSnapshot(percent = 90, isCharging = false, isPowerSaveMode = false)
            }
        controller = KeepAwakeController(backend)
        controller.updatePhonePolicy(PhoneKeepAwakePolicy(mode = PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING))
        controller.onRunStarted("run-race")
        assertFalse("Wake-lock must be released immediately on concurrent revocation", backend.held)
        assertTrue(backend.releaseCount >= 1)
    }

    @Test
    fun keepAwakeControllerTracksConcurrentRunsAndRefusesStaleServerHijack() =
        runBlocking {
            val backend = FakePhoneKeepAwakeBackend()
            val transport =
                object : RemoteHostKeepAwakeTransport {
                    var fetchCount = 0

                    override suspend fun fetchStatus(serverOrigin: String): Result<RemoteHostKeepAwakeState> {
                        fetchCount++
                        return Result.success(
                            RemoteHostKeepAwakeState(
                                serverOrigin = serverOrigin,
                                hostLabel = serverOrigin,
                                supported = true,
                                active = true,
                                mode = RemoteHostKeepAwakeMode.ACTIVE_RUNS_ONLY,
                            ),
                        )
                    }

                    override suspend fun setMode(
                        serverOrigin: String,
                        mode: RemoteHostKeepAwakeMode,
                    ): Result<RemoteHostKeepAwakeState> =
                        Result.success(
                            RemoteHostKeepAwakeState(
                                serverOrigin = serverOrigin,
                                hostLabel = serverOrigin,
                                supported = true,
                                active = mode != RemoteHostKeepAwakeMode.DISABLED,
                                mode = mode,
                            ),
                        )
                }
            val controller = KeepAwakeController(backend, transport)
            controller.updatePhonePolicy(
                PhoneKeepAwakePolicy(mode = PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING),
            )

            // Concurrent runs: stopping run-2 must NOT release wake-lock while run-1 is still active
            controller.onRunStarted("run-1")
            controller.onRunStarted("run-2")
            assertEquals(2, controller.state.value.phone.activeRunCount)
            assertTrue(controller.state.value.phone.cpuWakeLockHeld)

            controller.onRunStopped("run-2")
            assertEquals(1, controller.state.value.phone.activeRunCount)
            assertEquals("run-1", controller.state.value.phone.activeRunId)
            assertTrue(controller.state.value.phone.cpuWakeLockHeld)
            assertEquals(0, backend.releaseCount)

            controller.onRunStopped("run-1")
            assertEquals(0, controller.state.value.phone.activeRunCount)
            assertFalse(controller.state.value.phone.cpuWakeLockHeld)
            assertEquals(1, backend.releaseCount)

            // Stale server coroutine cannot hijack activeServerOrigin after bindServer(B)
            controller.bindServer("https://server-b.test", "Server B")
            controller.refreshRemoteHostStatus("https://server-b.test")
            assertEquals("https://server-b.test", controller.state.value.remoteHost.serverOrigin)
            assertEquals(1, transport.fetchCount)

            val ignoredRefresh = controller.refreshRemoteHostStatus("https://server-a.test")
            assertEquals("https://server-b.test", ignoredRefresh.serverOrigin)
            assertEquals("https://server-b.test", controller.state.value.remoteHost.serverOrigin)
            assertEquals(1, transport.fetchCount)

            val rejectedSet =
                controller.setRemoteHostMode(
                    "https://server-a.test",
                    RemoteHostKeepAwakeMode.ALWAYS_WHILE_GATEWAY_RUNNING,
                )
            assertTrue(rejectedSet.isFailure)
            assertEquals("https://server-b.test", controller.state.value.remoteHost.serverOrigin)
        }

    @Test
    fun keepAwakePolicyStoreRoundTripsFailsClosedClampsBoundsAndIsolatesAccounts() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val storeA = KeepAwakePolicyStore(prefs, "acct-a")
        val storeB = KeepAwakePolicyStore(prefs, "acct-b")

        // Missing entry defaults cleanly to OFF
        assertEquals(PhoneKeepAwakePolicy(), storeA.load())

        // Round-trip save & load across store instances backed by same prefs
        val policyA =
            PhoneKeepAwakePolicy(
                mode = PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING,
                maxLeaseDurationMs = 60L * 60_000L,
                minBatteryPercent = 20,
                releaseOnPowerSave = false,
            )
        storeA.save(policyA)
        assertEquals(policyA, KeepAwakePolicyStore(prefs, "acct-a").load())

        // Account key isolation: acct-b does not see acct-a's saved policy
        assertEquals(PhoneKeepAwakePolicy(), storeB.load())
        assertTrue(
            accountPreferenceName(
                KeepAwakePolicyStore.PREFS_FEATURE,
                UUID.nameUUIDFromBytes("acct-a".encodeToByteArray()),
            ) !=
                accountPreferenceName(
                    KeepAwakePolicyStore.PREFS_FEATURE,
                    UUID.nameUUIDFromBytes("acct-b".encodeToByteArray()),
                ),
        )

        // Bounds clamping on decode and save
        val clampedLow =
            KeepAwakePolicyStore.decode(
                """{"mode":"SCREEN_WHILE_VISIBLE","maxLeaseDurationMs":1000,""" +
                    """"minBatteryPercent":0,"releaseOnPowerSave":true}""",
            )
        assertEquals(PhoneKeepAwakeMode.SCREEN_WHILE_VISIBLE, clampedLow.mode)
        assertEquals(PhoneKeepAwakePolicy.MIN_LEASE_MS, clampedLow.maxLeaseDurationMs)
        assertEquals(PhoneKeepAwakePolicy.MIN_BATTERY_PERCENT, clampedLow.minBatteryPercent)

        val clampedHigh =
            KeepAwakePolicyStore.decode(
                """{"mode":"CPU_PARTIAL_WHILE_RUNNING","maxLeaseDurationMs":999999999999,""" +
                    """"minBatteryPercent":150,"releaseOnPowerSave":false}""",
            )
        assertEquals(PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING, clampedHigh.mode)
        assertEquals(PhoneKeepAwakePolicy.HARD_MAX_LEASE_MS, clampedHigh.maxLeaseDurationMs)
        assertEquals(PhoneKeepAwakePolicy.MAX_BATTERY_PERCENT, clampedHigh.minBatteryPercent)
        assertFalse(clampedHigh.releaseOnPowerSave)

        val overflowBattery =
            KeepAwakePolicyStore.decode(
                """{"mode":"CPU_PARTIAL_WHILE_RUNNING","minBatteryPercent":9999999999999}""",
            )
        assertEquals(PhoneKeepAwakePolicy.MAX_BATTERY_PERCENT, overflowBattery.minBatteryPercent)

        // Corrupt JSON, non-object JSON, unknown enum, non-string mode fail closed to OFF
        listOf(
            "",
            "   ",
            "{not-json",
            "[]",
            """{"mode":"UNKNOWN_MODE","maxLeaseDurationMs":900000}""",
            """{"mode":123,"maxLeaseDurationMs":900000}""",
            """{"maxLeaseDurationMs":900000}""",
        ).forEach { bad ->
            assertEquals(PhoneKeepAwakeMode.OFF, KeepAwakePolicyStore.decode(bad).mode)
        }

        // Wrong-type optional fields fall back safely without crashing or disabling power-save guard
        val wrongOptionals =
            KeepAwakePolicyStore.decode(
                """{"mode":"SCREEN_WHILE_VISIBLE","maxLeaseDurationMs":"abc",""" +
                    """"minBatteryPercent":12.5,"releaseOnPowerSave":"no"}""",
            )
        assertEquals(PhoneKeepAwakeMode.SCREEN_WHILE_VISIBLE, wrongOptionals.mode)
        assertEquals(PhoneKeepAwakePolicy.DEFAULT_MAX_LEASE_MS, wrongOptionals.maxLeaseDurationMs)
        assertEquals(PhoneKeepAwakePolicy.DEFAULT_MIN_BATTERY_PERCENT, wrongOptionals.minBatteryPercent)
        assertTrue(wrongOptionals.releaseOnPowerSave)

        // Non-String preference value (ClassCastException) fails closed to OFF
        val badTypePrefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        badTypePrefs.edit().putBoolean(KeepAwakePolicyStore.PREF_KEY, true).apply()
        assertEquals(PhoneKeepAwakePolicy(), KeepAwakePolicyStore(badTypePrefs).load())
    }

    @Test
    fun keepAwakeInitialPolicyForegroundGatingReleaseReasonsAndRemoteHonesty() =
        runBlocking {
            val backend = FakePhoneKeepAwakeBackend()
            val nowMs = 1_766_380_000_000L
            val initial =
                PhoneKeepAwakePolicy(
                    mode = PhoneKeepAwakeMode.SCREEN_WHILE_VISIBLE,
                    maxLeaseDurationMs = 15L * 60_000L,
                    minBatteryPercent = 20,
                    releaseOnPowerSave = true,
                )
            val controller =
                KeepAwakeController(
                    phoneBackend = backend,
                    remoteTransport = null,
                    nowProvider = { nowMs },
                    initialPolicy = initial,
                )
            assertEquals(initial, controller.state.value.phone.policy)

            // Foreground gating keeps screen on only while both foreground AND active flag are true
            val started = controller.onRunStarted("screen-1", nowMs = nowMs)
            assertTrue(started.keepScreenOnFlag)
            assertFalse(started.cpuWakeLockHeld)
            assertTrue(shouldKeepScreenOn(isForeground = true, keepScreenOnFlag = started.keepScreenOnFlag))
            assertFalse(shouldKeepScreenOn(isForeground = false, keepScreenOnFlag = started.keepScreenOnFlag))
            assertFalse(shouldKeepScreenOn(isForeground = true, keepScreenOnFlag = false))
            assertEquals(R.string.parity_keep_awake_status_screen, resolvePhoneKeepAwakeStatusRes(started))

            // Power save mode pauses screen keep-awake immediately
            backend.battery = BatteryStatusSnapshot(percent = 80, isCharging = false, isPowerSaveMode = true)
            controller.onBatteryOrClockChanged(backend.battery, nowMs = nowMs + 1_000L)
            val paused = controller.state.value.phone
            assertFalse(paused.keepScreenOnFlag)
            assertTrue(paused.batteryGuardBlocked)
            assertEquals(KeepAwakeReleaseReason.POWER_SAVE_MODE, paused.lastReleaseReason)
            assertEquals(R.string.parity_keep_awake_status_blocked, resolvePhoneKeepAwakeStatusRes(paused))

            // Stopping the last run clears batteryGuardBlocked so idle state is never labeled paused
            controller.onRunStopped("screen-1")
            assertFalse(controller.state.value.phone.batteryGuardBlocked)
            assertEquals(
                R.string.parity_keep_awake_status_armed,
                resolvePhoneKeepAwakeStatusRes(controller.state.value.phone),
            )

            // Disabling releaseOnPowerSave permits screen keep-awake during power save until lease expiry
            controller.onRunStarted("screen-1", nowMs = nowMs + 1_500L)
            controller.updatePhonePolicy(initial.copy(releaseOnPowerSave = false), nowMs = nowMs + 2_000L)
            assertTrue(controller.state.value.phone.keepScreenOnFlag)
            controller.onBatteryOrClockChanged(
                backend.battery,
                nowMs = nowMs + 2_000L + initial.maxLeaseDurationMs,
            )
            assertFalse(controller.state.value.phone.keepScreenOnFlag)
            assertEquals(KeepAwakeReleaseReason.LEASE_EXPIRED, controller.state.value.phone.lastReleaseReason)

            // Sign-out clears batteryGuardBlocked, releases CPU wake-lock, and blocks reacquire
            controller.updatePhonePolicy(
                initial.copy(mode = PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING, releaseOnPowerSave = true),
                nowMs = nowMs + 2_500L,
            )
            assertTrue(controller.state.value.phone.batteryGuardBlocked)
            controller.onRevokedOrSignOut()
            assertFalse(controller.state.value.phone.batteryGuardBlocked)
            assertEquals(KeepAwakeReleaseReason.REVOKED_OR_SIGNED_OUT, controller.state.value.phone.lastReleaseReason)

            backend.battery = BatteryStatusSnapshot(percent = 80, isCharging = false, isPowerSaveMode = false)
            controller.updatePhonePolicy(
                initial.copy(mode = PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING),
                nowMs = nowMs + 3_000L,
            )
            assertFalse(controller.state.value.phone.cpuWakeLockHeld)
            assertTrue(controller.onRunStarted("screen-2", nowMs = nowMs + 3_100L).cpuWakeLockHeld)
            controller.onRevokedOrSignOut()
            assertFalse(controller.state.value.phone.cpuWakeLockHeld)
            assertEquals(KeepAwakeReleaseReason.REVOKED_OR_SIGNED_OUT, controller.state.value.phone.lastReleaseReason)
            assertEquals(1, backend.releaseCount)
            assertFalse(controller.onRunStarted("screen-after-signout", nowMs = nowMs + 4_000L).cpuWakeLockHeld)

            // Lease recheck delay handles expired, near-expiry, and backward wall-clock jumps
            assertEquals(50L, nextLeaseRecheckDelayMs(leaseExpiresAtMs = 1_000L, nowMs = 1_000L))
            assertEquals(50L, nextLeaseRecheckDelayMs(leaseExpiresAtMs = 900L, nowMs = 1_000L))
            assertEquals(5_050L, nextLeaseRecheckDelayMs(leaseExpiresAtMs = 6_000L, nowMs = 1_000L))
            assertEquals(60_000L, nextLeaseRecheckDelayMs(leaseExpiresAtMs = 86_401_000L, nowMs = 1_000L))

            // Honest remote-host status with remoteTransport == null
            controller.bindServer("https://remote.example", "remote.example")
            val remote = controller.refreshRemoteHostStatus("https://remote.example")
            assertFalse(remote.supported)
            assertEquals(RemoteHostKeepAwakeMode.UNSUPPORTED, remote.mode)
            assertEquals(
                RemoteHostKeepAwakeNoticeKind.LOCAL_PHONE,
                resolveRemoteHostKeepAwakeKind(isLocalPhoneServer = true, remoteHost = remote),
            )
            assertEquals(
                RemoteHostKeepAwakeNoticeKind.UNSUPPORTED_REMOTE,
                resolveRemoteHostKeepAwakeKind(isLocalPhoneServer = false, remoteHost = remote),
            )
            assertEquals(
                RemoteHostKeepAwakeNoticeKind.SUPPORTED_REMOTE,
                resolveRemoteHostKeepAwakeKind(
                    isLocalPhoneServer = false,
                    remoteHost = remote.copy(supported = true),
                ),
            )
        }

    // -------------------------------------------------------------------------
    // 4. OS05 Quick Tile Modes, Preferences Intent Guard & LAST_CHAT Resolution
    // -------------------------------------------------------------------------

    @Test
    fun quickTileModesRoundTripWireAndResolvePresentationAcrossAllModes() {
        QuickTileActionMode.entries.forEach { mode ->
            assertEquals(mode, QuickTileActionMode.fromWire(mode.wireValue))
            assertEquals(mode, QuickTileActionMode.fromWire("  ${mode.wireValue.uppercase()}  "))

            val signedOut = resolveQuickTilePresentation(mode, signedIn = false, activeRunCount = 3)
            assertEquals(Tile.STATE_INACTIVE, signedOut.tileState)
            assertEquals("Hermes", signedOut.label)
            assertEquals("点击打开并连接", signedOut.subtitle)
            assertEquals(mode, signedOut.mode)

            val idle = resolveQuickTilePresentation(mode, signedIn = true, activeRunCount = 0)
            assertEquals(Tile.STATE_ACTIVE, idle.tileState)
            assertEquals(mode.label, idle.label)
            assertEquals(mode.subtitleIdle, idle.subtitle)
            assertEquals(mode, idle.mode)

            val clamped = resolveQuickTilePresentation(mode, signedIn = true, activeRunCount = -2)
            assertEquals(idle, clamped)

            val busy = resolveQuickTilePresentation(mode, signedIn = true, activeRunCount = 2)
            assertEquals(Tile.STATE_ACTIVE, busy.tileState)
            assertEquals(mode.label, busy.label)
            assertEquals("2 个任务运行中", busy.subtitle)
            assertEquals(mode, busy.mode)
        }
        assertEquals(QuickTileActionMode.NEW_CHAT, QuickTileActionMode.fromWire(null))
        assertEquals(QuickTileActionMode.NEW_CHAT, QuickTileActionMode.fromWire("unknown_mode"))
    }

    @Test
    fun quickTilePreferencesIntentValidationFailsClosedOnForeignOrInvalidInputs() {
        val action = TileService.ACTION_QS_TILE_PREFERENCES
        val expectedClass = HermesQuickTileService::class.java.name

        assertTrue(isValidQuickTilePreferencesIntent(action, null, pkg))
        assertTrue(
            isValidQuickTilePreferencesIntent(
                action = action,
                componentPackage = null,
                componentClass = null,
                hasComponentExtra = false,
                expectedPackage = pkg,
            ),
        )
        assertTrue(
            isValidQuickTilePreferencesIntent(
                action = action,
                componentPackage = pkg,
                componentClass = expectedClass,
                hasComponentExtra = true,
                expectedPackage = pkg,
            ),
        )

        assertFalse(isValidQuickTilePreferencesIntent("android.intent.action.VIEW", null, pkg))
        assertFalse(isValidQuickTilePreferencesIntent(null, null, pkg))
        assertFalse(isValidQuickTilePreferencesIntent(action, null, ""))
        assertFalse(isValidQuickTilePreferencesIntent(null as Intent?, pkg))
        assertFalse(
            isValidQuickTilePreferencesIntent(
                action = action,
                componentPackage = "com.foreign.app",
                componentClass = expectedClass,
                hasComponentExtra = true,
                expectedPackage = pkg,
            ),
        )
        assertFalse(
            isValidQuickTilePreferencesIntent(
                action = action,
                componentPackage = pkg,
                componentClass = "app.hermes.android.OtherTileService",
                hasComponentExtra = true,
                expectedPackage = pkg,
            ),
        )
        assertFalse(
            isValidQuickTilePreferencesIntent(
                action = action,
                componentPackage = null,
                componentClass = null,
                hasComponentExtra = true,
                expectedPackage = pkg,
            ),
        )
    }

    @Test
    fun quickTileLastChatPrefersActiveRealChatAndResolvesLatestAuthorizedDirectoryOrLocalSession() =
        withQuickTileReviewFixture { account, state, sprint, access ->
            val lastChatDelivery = InboundDelivery(ParityInboundAction.QuickTile(QuickTileActionMode.LAST_CHAT), account, state)
            val deepLinkDelivery =
                InboundDelivery(
                    ParityInboundAction.DeepLink(requireNotNull(parseHermesDeepLink("hermes://launch"))),
                    account,
                    state,
                )
            val explicitProfileLink =
                InboundDelivery(
                    ParityInboundAction.DeepLink(requireNotNull(parseHermesDeepLink("hermes://launch?profile=alpha"))),
                    account,
                    state,
                )
            val noRecipient: (String) -> PrivateDraftRecipient? = { error("Unexpected draft recipient lookup") }

            // 1. Zero history with composer owned by alpha -> reveals composer without failing.
            state.composer.botProfile = "alpha"
            state.currentKey = state.composer.key
            val emptyReview = requireNotNull(lastChatDelivery.review(state, "alpha", access, noRecipient))
            assertNull(emptyReview.session)
            assertNull(emptyReview.draft)
            assertEquals(state.composer.key, emptyReview.origin?.sessionKey)

            // 2. Zero history while composer belongs to beta -> origin null so openBotDraft runs cleanly.
            state.composer.botProfile = "beta"
            val otherComposerReview = requireNotNull(lastChatDelivery.review(state, "alpha", access, noRecipient))
            assertNull(otherComposerReview.session)
            assertNull(otherComposerReview.origin)
            // Non-LAST_CHAT CHAT deep-link without explicit profile still rejects mismatched current chat.
            assertNull(deepLinkDelivery.review(state, "alpha", access, noRecipient))

            // 3. Directory populated: skips archived, external, unknown, other-bot, revoked, and archived/external local rows.
            state.composer.botProfile = "alpha"
            sprint.markPhysicalSessionDenied(profileSessionKey("alpha", "s-denied"))
            val localArchivedOverride =
                SessionState("local-archived-override").apply {
                    botProfile = "alpha"
                    sessionId = "s-local-archived"
                    archivedKnown = true
                }
            val localExternalOverride =
                SessionState("local-external-override").apply {
                    botProfile = "alpha"
                    sessionId = "s-local-ext"
                    sourceChannel = "discord"
                }
            state.sessions[localArchivedOverride.key] = localArchivedOverride
            state.sessions[localExternalOverride.key] = localExternalOverride
            state.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-archived"),
                                aliases = emptySet(),
                                title = "Archived",
                                startedAt = 999L,
                                running = false,
                                archived = true,
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-external"),
                                aliases = emptySet(),
                                title = "Telegram",
                                startedAt = 998L,
                                running = false,
                                source = "telegram",
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-unknown"),
                                aliases = emptySet(),
                                title = "Unknown",
                                startedAt = 997L,
                                running = false,
                                source = "",
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("beta", "s-beta"),
                                aliases = emptySet(),
                                title = "Beta",
                                startedAt = 996L,
                                running = false,
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-denied"),
                                aliases = emptySet(),
                                title = "Denied",
                                startedAt = 995L,
                                running = false,
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-local-archived"),
                                aliases = emptySet(),
                                title = "Local Archived",
                                startedAt = 994L,
                                running = false,
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-local-ext"),
                                aliases = emptySet(),
                                title = "Local External",
                                startedAt = 993L,
                                running = false,
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-tie-b"),
                                aliases = emptySet(),
                                title = "Tie B",
                                startedAt = 900L,
                                lastActiveAt = 0L,
                                running = false,
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-tie-a"),
                                aliases = emptySet(),
                                title = "Tie A",
                                startedAt = 100L,
                                lastActiveAt = 900L,
                                running = false,
                            ),
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-older"),
                                aliases = emptySet(),
                                title = "Older",
                                startedAt = 100L,
                                lastActiveAt = 800L,
                                running = false,
                            ),
                        ),
                )
            val fromDirectory = requireNotNull(lastChatDelivery.review(state, "alpha", access, noRecipient))
            assertNull(fromDirectory.origin)
            assertEquals(profileSessionKey("alpha", "s-tie-a"), fromDirectory.session?.directory?.sessionId)

            // Non-LAST_CHAT CHAT deep-link behavior stays untouched: stays on composer rather than auto-jumping.
            val normalDeepLinkReview = requireNotNull(deepLinkDelivery.review(state, "alpha", access, noRecipient))
            assertNull(normalDeepLinkReview.session)
            assertEquals(state.composer.key, normalDeepLinkReview.origin?.sessionKey)
            val explicitReview = requireNotNull(explicitProfileLink.review(state, "alpha", access, noRecipient))
            assertNull(explicitReview.session)
            assertNull(explicitReview.origin)

            // 4. Active real chat of owner wins immediately as origin.
            val activeChat =
                SessionState("active-chat").apply {
                    botProfile = "alpha"
                    sessionId = "s-active"
                }
            state.sessions[activeChat.key] = activeChat
            state.currentKey = activeChat.key
            val activeReview = requireNotNull(lastChatDelivery.review(state, "alpha", access, noRecipient))
            assertNull(activeReview.session)
            assertEquals(activeChat.key, activeReview.origin?.sessionKey)

            // 5. Local-only fallback skips placeholder, stale, hosted room, archived, external,
            // other-bot, revoked, and directory-blocked rows.
            state.currentKey = state.composer.key
            state.sessions.clear()
            state.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = profileSessionKey("alpha", "s-dir-archived"),
                                aliases = setOf(profileSessionKey("alpha", "s-dir-alias-archived")),
                                title = "Archived in directory",
                                startedAt = 5000L,
                                running = false,
                                archived = true,
                            ),
                        ),
                )
            val candidates =
                listOf(
                    SessionState("loc-placeholder").apply {
                        botProfile = "alpha"
                        sessionId = "s-placeholder"
                        placeholderSid = true
                        localMessageActivityAt = 9000L
                    },
                    SessionState("loc-stale").apply {
                        botProfile = "alpha"
                        sessionId = "s-stale"
                        stale = true
                        localMessageActivityAt = 8900L
                    },
                    SessionState("loc-room").apply {
                        botProfile = "alpha"
                        sessionId = "s-room"
                        hostedRoomKey = "room-1"
                        localMessageActivityAt = 8800L
                    },
                    SessionState("loc-archived").apply {
                        botProfile = "alpha"
                        sessionId = "s-archived-local"
                        archivedKnown = true
                        localMessageActivityAt = 8700L
                    },
                    SessionState("loc-ext").apply {
                        botProfile = "alpha"
                        sessionId = "s-ext-local"
                        sourceChannel = "telegram"
                        localMessageActivityAt = 8600L
                    },
                    SessionState("loc-beta").apply {
                        botProfile = "beta"
                        sessionId = "s-beta-local"
                        localMessageActivityAt = 8500L
                    },
                    SessionState("loc-denied").apply {
                        botProfile = "alpha"
                        sessionId = "s-denied"
                        localMessageActivityAt = 8400L
                    },
                    SessionState("loc-dir-archived").apply {
                        botProfile = "alpha"
                        sessionId = "s-dir-archived"
                        localMessageActivityAt = 8300L
                    },
                    SessionState("loc-dir-alias-archived").apply {
                        botProfile = "alpha"
                        sessionId = "s-dir-alias-archived"
                        localMessageActivityAt = 8250L
                    },
                    SessionState("loc-older").apply {
                        botProfile = "alpha"
                        sessionId = "s-local-older"
                        updatedAt = 200L
                        localMessageActivityAt = 300L
                    },
                    SessionState("loc-newest").apply {
                        botProfile = "alpha"
                        sessionId = "s-local-newest"
                        updatedAt = 200L
                        localMessageActivityAt = 700L
                    },
                )
            candidates.forEach { state.sessions[it.key] = it }
            val fromLocal = requireNotNull(lastChatDelivery.review(state, "alpha", access, noRecipient))
            assertNull(fromLocal.origin)
            assertNull(fromLocal.session?.directory)
            assertEquals("s-local-newest", fromLocal.session?.local?.sessionId)
            assertEquals(candidates.last().key, fromLocal.session?.local?.sessionKey)

            // Active current session blocked via directory alias falls back to latest valid local session.
            state.currentKey = "loc-dir-alias-archived"
            val blockedActiveReview = requireNotNull(lastChatDelivery.review(state, "alpha", access, noRecipient))
            assertNull(blockedActiveReview.origin)
            assertEquals("s-local-newest", blockedActiveReview.session?.local?.sessionId)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withQuickTileReviewFixture(block: (DashboardAccount, ChatState, SprintWorkspaceController, TaskAccess) -> Unit) =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                withDashboardTestApi { _, api ->
                    val state =
                        ChatState(
                            ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()),
                        ).apply { logged = true }
                    try {
                        val profiles =
                            BotProfileStore(
                                BotProfileClient { _, _, _ -> error("No profile requests") },
                                loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
                                dispatcher = Dispatchers.Unconfined,
                            )
                        profiles.refreshDirectory()
                        val storage = api.storageScopeFor(requireNotNull(api.identity))
                        val account = DashboardAccount(api, storage, "test-owner")
                        val sprint =
                            SprintWorkspaceController(
                                OfflineComposerFixture(),
                                api,
                                storage.key,
                                state.appScope,
                                { state.authGeneration },
                                { state.logged },
                            )
                        val access = TaskAccess(api, state, profiles, sprint)
                        block(account, state, sprint, access)
                    } finally {
                        state.appScope.cancel()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
}

private class FakePhoneKeepAwakeBackend : PhoneKeepAwakeBackend {
    var battery = BatteryStatusSnapshot(percent = 90, isCharging = false, isPowerSaveMode = false)
    var acquireCount = 0
    var releaseCount = 0
    var lastAcquiredTimeoutMs: Long? = null

    override fun acquirePartialCpuLock(timeoutMs: Long): Boolean {
        acquireCount++
        lastAcquiredTimeoutMs = timeoutMs
        return true
    }

    override fun releasePartialCpuLock() {
        releaseCount++
    }

    override fun readBatteryStatus(): BatteryStatusSnapshot = battery
}
