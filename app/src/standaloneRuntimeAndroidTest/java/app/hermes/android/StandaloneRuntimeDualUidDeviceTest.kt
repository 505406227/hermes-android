package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.runtime.contract.RuntimeGatewayStatsResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimePingResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Dual-UID standalone runtime instrumentation tests (slices 1 & 2).
 *
 * Requires both `:app` and `:runtime` APKs built with `-PenableStandaloneRuntime=true` and signed
 * with the same key (debug builds fall back to `:runtime`'s own signing certificate digest).
 *
 * `test05`–`test07` additionally require `-PenableStandaloneRuntimeSyntheticFixture=true` (which
 * wires the debug-only loopback fixture into `:runtime`'s `debug` sourceSet only) and record
 * dual-UID IPC, targeted ticket revocation, and active turn stop cancellation evidence ONLY — not
 * real Hermes engine execution inside `:runtime`.
 *
 * Note: verifying rejection of a third-party caller signed with a DIFFERENT key requires
 * installing a separate probe APK on the test host/emulator.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@RunWith(AndroidJUnit4::class)
class StandaloneRuntimeDualUidDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val runtimePackage =
        if (BuildConfig.DEBUG) {
            StandaloneRuntimeProtocol.DEBUG_RUNTIME_PACKAGE
        } else {
            StandaloneRuntimeProtocol.RUNTIME_PACKAGE
        }

    private val userId = "user-slice1"
    private val deviceId = "device-slice1"
    private val botScope = "bot-slice1"

    private fun makeGrant(
        grantId: String,
        user: String = userId,
        device: String = deviceId,
        bot: String = botScope,
        ops: Collection<RuntimeOperation> =
            listOf(
                RuntimeOperation.GATEWAY_STATS,
                RuntimeOperation.ISSUE_TICKET,
                RuntimeOperation.PING,
                RuntimeOperation.REVOKE_GRANT,
                RuntimeOperation.START_GATEWAY,
                RuntimeOperation.STOP,
            ),
        expiresAtEpochMs: Long = System.currentTimeMillis() + 60_000L,
        generation: Long = 0L,
        revoked: Boolean = false,
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = grantId,
            userId = user,
            deviceId = device,
            botScope = bot,
            allowedOps = ops,
            expiresAtEpochMs = expiresAtEpochMs,
            revocationGeneration = generation,
            revoked = revoked,
        )

    private fun readLiveMinGeneration(client: StandaloneRuntimeClient): Long {
        var probeGen = lastObservedMinGen
        var attempt = 0
        while (probeGen <= MAX_LIVE_GEN_PROBE) {
            val probe =
                makeGrant(
                    grantId = "grant-gen-probe-$attempt",
                    ops = listOf(RuntimeOperation.PING),
                    generation = probeGen,
                )
            try {
                val live = client.ping(probe, userId, deviceId, botScope).minGeneration
                if (live > lastObservedMinGen) lastObservedMinGen = live
                return live
            } catch (denied: SecurityException) {
                if (denied.message?.contains("generation_revoked") != true) throw denied
                probeGen = if (probeGen == 0L) 1L else probeGen * 2L
                attempt += 1
            }
        }
        fail("Unable to probe live minGeneration up to $MAX_LIVE_GEN_PROBE")
        error("unreachable")
    }

    private fun connectClient(): StandaloneRuntimeClient {
        val client = StandaloneRuntimeClient(context, runtimePackage)
        assertTrue("bindService to $runtimePackage must succeed", client.connect())
        assertTrue("StandaloneRuntimeService must connect within timeout", client.awaitConnected(5_000L))
        return client
    }

    @Test
    fun test01_distinctUidPingAndScopedTicketIssuanceAndRevocation() {
        val client = connectClient()
        try {
            val baseGen = readLiveMinGeneration(client)
            val adminGrant = makeGrant("grant-admin-1", generation = baseGen)
            val ping = client.ping(adminGrant, userId, deviceId, botScope)
            val runtimeUid =
                context.packageManager
                    .getApplicationInfo(runtimePackage, PackageManager.ApplicationInfoFlags.of(0L))
                    .uid
            assertNotEquals("serviceUid must differ from caller UID", Process.myUid(), ping.serviceUid)
            assertEquals("serviceUid must match installed runtime package UID", runtimeUid, ping.serviceUid)
            assertEquals(Process.myUid(), ping.callingUid)
            assertEquals(false, ping.stopped)

            val ticketGrant = makeGrant("grant-ticket-1", generation = baseGen)
            val ticket = client.issueTicket(ticketGrant, userId, deviceId, botScope)
            assertEquals(ping.serviceUid, ticket.serviceUid)
            assertEquals(Process.myUid(), ticket.callingUid)
            assertEquals("grant-ticket-1", ticket.grantId)
            assertTrue("Ticket must satisfy PhoneProtocol.ticket", PhoneProtocol.ticket.matches(ticket.ticketId))
            assertEquals(1, client.activeLeaseCount())

            val revoke =
                client.revokeGrant(
                    grant = adminGrant,
                    expectedUserId = userId,
                    expectedDeviceId = deviceId,
                    expectedBotScope = botScope,
                    targetGrantId = "grant-ticket-1",
                    bumpGeneration = false,
                )
            assertEquals(1, revoke.droppedTickets)
            assertEquals(0, client.activeLeaseCount())

            try {
                client.issueTicket(ticketGrant, userId, deviceId, botScope)
                fail("Revoked grant must throw SecurityException")
            } catch (expected: SecurityException) {
                assertTrue(expected.message.orEmpty().contains("grant_revoked"))
            }

            val bumpGrant = makeGrant("grant-admin-gen1", generation = baseGen + 1L)
            val bump =
                client.revokeGrant(
                    grant = adminGrant,
                    expectedUserId = userId,
                    expectedDeviceId = deviceId,
                    expectedBotScope = botScope,
                    targetGrantId = "",
                    bumpGeneration = true,
                )
            assertEquals(baseGen + 1L, bump.minGeneration)
            try {
                client.issueTicket(adminGrant, userId, deviceId, botScope)
                fail("Pre-bump generation grant must throw SecurityException")
            } catch (expected: SecurityException) {
                assertTrue(expected.message.orEmpty().contains("generation_revoked"))
            }
            val nextTicket = client.issueTicket(bumpGrant, userId, deviceId, botScope)
            assertEquals(baseGen + 1L, nextTicket.generation)
        } finally {
            client.close()
        }
    }

    @Test
    fun test02_revokedGrantAndGenerationPersistAcrossCloseAndRebind() {
        val nextGeneration: Long
        val client = connectClient()
        try {
            val baseGen = readLiveMinGeneration(client)
            val adminGrant = makeGrant("grant-persist-admin", generation = baseGen)
            val revoke =
                client.revokeGrant(
                    grant = adminGrant,
                    expectedUserId = userId,
                    expectedDeviceId = deviceId,
                    expectedBotScope = botScope,
                    targetGrantId = "grant-persist-target",
                    bumpGeneration = true,
                )
            nextGeneration = revoke.minGeneration
            assertTrue("generation must advance after bump", nextGeneration > baseGen)
        } finally {
            // Releases the sole binding so onUnbind/onDestroy runs before the fresh rebind below.
            client.close()
        }

        val rebound = connectClient()
        try {
            val revokedAtNewGen = makeGrant("grant-persist-target", generation = nextGeneration)
            assertSecurityDenied("grant_revoked") {
                rebound.issueTicket(revokedAtNewGen, userId, deviceId, botScope)
            }

            val staleGeneration = makeGrant("grant-persist-stale", generation = nextGeneration - 1L)
            assertSecurityDenied("generation_revoked") {
                rebound.issueTicket(staleGeneration, userId, deviceId, botScope)
            }

            val freshGrant = makeGrant("grant-persist-fresh", generation = nextGeneration)
            val ping = rebound.ping(freshGrant, userId, deviceId, botScope)
            assertEquals(nextGeneration, ping.minGeneration)
            assertEquals(false, ping.stopped)
            val ticket = rebound.issueTicket(freshGrant, userId, deviceId, botScope)
            assertEquals(nextGeneration, ticket.generation)
        } finally {
            rebound.close()
        }
    }

    @Test
    fun test03_invalidExpiredAndWrongScopeGrantsThrowSecurityException() {
        val client = connectClient()
        try {
            val liveGen = readLiveMinGeneration(client)
            val valid = makeGrant("grant-valid-3", generation = liveGen)
            client.ping(valid, userId, deviceId, botScope)

            val expired =
                makeGrant(
                    grantId = "grant-expired",
                    expiresAtEpochMs = System.currentTimeMillis() - 1_000L,
                    generation = liveGen,
                )
            assertSecurityDenied("grant_expired") { client.issueTicket(expired, userId, deviceId, botScope) }

            val wrongUser = makeGrant("grant-wrong-user", user = "other-user", generation = liveGen)
            assertSecurityDenied("user_scope_mismatch") { client.issueTicket(wrongUser, userId, deviceId, botScope) }

            val wrongDevice = makeGrant("grant-wrong-device", device = "other-device", generation = liveGen)
            assertSecurityDenied("device_scope_mismatch") {
                client.issueTicket(wrongDevice, userId, deviceId, botScope)
            }

            val wrongBot = makeGrant("grant-wrong-bot", bot = "other-bot", generation = liveGen)
            assertSecurityDenied("bot_scope_mismatch") { client.issueTicket(wrongBot, userId, deviceId, botScope) }

            val pingOnly = makeGrant("grant-ping-only", ops = listOf(RuntimeOperation.PING), generation = liveGen)
            assertSecurityDenied("operation_not_allowed") { client.issueTicket(pingOnly, userId, deviceId, botScope) }
        } finally {
            client.close()
        }
    }

    @Test
    fun test04_stopDropsTicketsAndRefusesSubsequentTicketsWithoutAutoResume() {
        val probeBinderRef = AtomicReference<IBinder?>()
        val probeConnected = CountDownLatch(1)
        val probeConnection =
            object : ServiceConnection {
                override fun onServiceConnected(
                    name: ComponentName?,
                    service: IBinder?,
                ) {
                    probeBinderRef.set(service)
                    probeConnected.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    probeBinderRef.set(null)
                }
            }
        val intent =
            Intent().apply {
                component = ComponentName(runtimePackage, StandaloneRuntimeProtocol.SERVICE_CLASS)
            }
        val preStopGrant: RuntimeIpcGrant
        val postStopGeneration: Long
        val probeBound = context.bindService(intent, probeConnection, Context.BIND_AUTO_CREATE)
        try {
            assertTrue(probeBound)
            assertTrue(probeConnected.await(5_000L, TimeUnit.MILLISECONDS))
            val probeBinder = requireNotNull(probeBinderRef.get())

            val client = connectClient()
            try {
                // Anchor preStopGrant to the live minGeneration so this test passes both in suite and standalone.
                val liveGeneration = readLiveMinGeneration(client)
                preStopGrant = makeGrant("grant-stop-test", generation = liveGeneration)
                val issued = client.issueTicket(preStopGrant, userId, deviceId, botScope)
                assertEquals("grant-stop-test", issued.grantId)

                val stop = client.stop(preStopGrant, userId, deviceId, botScope)
                assertTrue(stop.stopped)
                assertEquals(1, stop.droppedTickets)
                assertTrue("stop() must advance minGeneration", stop.minGeneration > preStopGrant.revocationGeneration)
                postStopGeneration = stop.minGeneration
                assertEquals(RuntimeConnectionState.STOPPED, client.state())
                assertEquals(0, client.activeLeaseCount())

                try {
                    client.issueTicket(preStopGrant, userId, deviceId, botScope)
                    fail("Stopped client must fail closed without auto-resuming")
                } catch (_: IllegalStateException) {
                    // Expected client-side refusal after stop.
                }

                assertSecurityDenied("generation_revoked") {
                    rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_PING, preStopGrant)
                }

                val postStopGrant = makeGrant("grant-post-stop", generation = postStopGeneration)
                val postStopPing =
                    RuntimePingResponse.fromJsonString(
                        rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_PING, postStopGrant),
                    )
                assertTrue(postStopPing.stopped)
                assertEquals(0, postStopPing.activeTicketCount)

                assertSecurityDenied("stopped") {
                    RuntimeTicketResponse.fromJsonString(
                        rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_ISSUE_TICKET, postStopGrant),
                    )
                }
            } finally {
                client.close()
            }
        } finally {
            if (probeBound) {
                try {
                    context.unbindService(probeConnection)
                } catch (_: IllegalArgumentException) {
                    // Already unbound.
                }
            }
        }

        // Rebind starts a fresh session where pre-stop grants stay denied and higher generation succeeds.
        val rebound = connectClient()
        try {
            assertSecurityDenied("generation_revoked") {
                rebound.issueTicket(preStopGrant, userId, deviceId, botScope)
            }
            val freshGrant = makeGrant("grant-after-stop-rebind", generation = postStopGeneration)
            val ping = rebound.ping(freshGrant, userId, deviceId, botScope)
            assertEquals(false, ping.stopped)
            assertEquals(postStopGeneration, ping.minGeneration)
        } finally {
            rebound.close()
        }
    }

    @Test
    fun test05_productionApiRunsFullTurnOverDualUidStandaloneRuntime() =
        runBlocking {
            val client = connectClient()
            var access: PhoneAccess? = null
            try {
                val liveGen = readLiveMinGeneration(client)
                val sessionGrant = makeGrant("grant-s2-full-turn", generation = liveGen)
                val start = client.startGateway(sessionGrant, userId, deviceId, botScope)
                val runtimeUid =
                    context.packageManager
                        .getApplicationInfo(runtimePackage, PackageManager.ApplicationInfoFlags.of(0L))
                        .uid
                assertNotEquals("serviceUid must differ from caller UID", Process.myUid(), start.serviceUid)
                assertEquals(runtimeUid, start.serviceUid)
                assertTrue(start.gatewayRunning)
                assertTrue("home must satisfy PhoneProtocol.instance", PhoneProtocol.instance.matches(start.home))

                val binding =
                    StandalonePhoneBinding(
                        bridge = client,
                        grantProvider = { sessionGrant },
                        expectedUserId = userId,
                        expectedDeviceId = deviceId,
                        expectedBotScope = botScope,
                    )
                access = PhoneAccess(start.home, start.port, binding)
                val api = Api(context, access)

                val directory = withTimeout(15_000L) { api.nativeGateway.profileDirectory() }
                assertTrue(directory.profiles.contains("default"))
                assertEquals("default", directory.defaultProfile)

                val connection = withTimeout(15_000L) { api.nativeGateway.open() }
                try {
                    val key = Api.newIdempotencyKey()
                    val attached = withTimeout(15_000L) { attachNative(connection, null, key) }
                    assertEquals(NativeChatContract.SessionAuthority, attached.contract)
                    val checkpoint =
                        NativeCheckpoint(
                            attached.snapshot.getString("replay_epoch"),
                            attached.snapshot.getLong("last_sequence"),
                        )
                    val stream = NativeTurnStream(checkpoint)
                    val turn = LiveTurn().apply { native = stream }
                    val completion =
                        withTimeout(30_000L) {
                            stream.read(
                                connection,
                                attached,
                                turn,
                                "hello-standalone-dual-uid",
                                key,
                                false,
                                checkpoint,
                                save = { true },
                            )
                        }
                    assertEquals("completed", completion.status)
                    assertEquals("synthetic-reply:hello-standalone-dual-uid", turn.streamedText.trim())

                    val history =
                        withTimeout(15_000L) {
                            api.getSessionMessagesOutcome(attached.storedSessionId, "default")
                        }
                    assertTrue(
                        "Expected Success history outcome, got $history",
                        history is SessionMessagesOutcome.Success,
                    )
                    val messages = (history as SessionMessagesOutcome.Success).messages
                    assertTrue(messages.any { it.role == "user" && it.content.contains("hello-standalone-dual-uid") })
                    assertTrue(
                        messages.any {
                            it.role == "assistant" && it.content.contains("synthetic-reply:hello-standalone-dual-uid")
                        },
                    )
                } finally {
                    connection.close()
                }

                val stats = client.gatewayStats(sessionGrant, userId, deviceId, botScope)
                assertTrue(stats.gatewayRunning)
                assertEquals(0, stats.activeTurnCount)
                assertTrue("Expected completedTurnCount >= 1", stats.completedTurnCount >= 1)
            } finally {
                access?.release()
                client.close()
            }
        }

    @Test
    fun test06_ticketRevocationRejectsHttp401WhileGatewayStaysAliveForValidGrant() =
        runBlocking {
            val client = connectClient()
            val wsClient =
                OkHttpClient
                    .Builder()
                    .proxy(Proxy.NO_PROXY)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build()
            var accessA: PhoneAccess? = null
            var accessB: PhoneAccess? = null
            var wrongModeAccess: PhoneAccess? = null
            var wsA: WebSocket? = null
            var wsB: WebSocket? = null
            var httpTicketWs: WebSocket? = null
            try {
                val liveGen = readLiveMinGeneration(client)
                val adminGrant = makeGrant("grant-s2-rev-admin", generation = liveGen + 1L)
                val grantA = makeGrant("grant-s2-rev-a", generation = liveGen)
                val grantB = makeGrant("grant-s2-rev-b", generation = liveGen + 1L)
                val start = client.startGateway(adminGrant, userId, deviceId, botScope)
                assertTrue(start.gatewayRunning)

                val ticketA = client.issueTicket(grantA, userId, deviceId, botScope, socket = false)
                val ticketB = client.issueTicket(grantB, userId, deviceId, botScope, socket = false)
                val wsTicketA = client.issueTicket(grantA, userId, deviceId, botScope, socket = true)
                val wsTicketB = client.issueTicket(grantB, userId, deviceId, botScope, socket = true)
                assertTrue(PhoneProtocol.ticket.matches(ticketA.ticketId))
                assertTrue(PhoneProtocol.ticket.matches(ticketB.ticketId))
                assertTrue(PhoneProtocol.ticket.matches(wsTicketA.ticketId))
                assertTrue(PhoneProtocol.ticket.matches(wsTicketB.ticketId))

                val wsUrl = "http://127.0.0.1:${start.port}/api/ws"
                val wsAReady = CountDownLatch(1)
                val wsAClosed = CountDownLatch(1)
                wsA =
                    wsClient.newWebSocket(
                        wsUpgradeRequest(wsUrl, wsTicketA.ticketId),
                        object : WebSocketListener() {
                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                if (text.contains("gateway.ready")) {
                                    wsAReady.countDown()
                                }
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                wsAClosed.countDown()
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                wsAClosed.countDown()
                            }
                        },
                    )
                val wsBReady = CountDownLatch(1)
                val wsBPingOk = CountDownLatch(1)
                val wsBFailed = AtomicBoolean(false)
                wsB =
                    wsClient.newWebSocket(
                        wsUpgradeRequest(wsUrl, wsTicketB.ticketId),
                        object : WebSocketListener() {
                            override fun onMessage(
                                webSocket: WebSocket,
                                text: String,
                            ) {
                                val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
                                if (frame.optJSONObject("params")?.optString("type") == "gateway.ready") {
                                    wsBReady.countDown()
                                } else if (
                                    frame.opt("id") == "ping-b" &&
                                    frame.optJSONObject("result")?.optBoolean("ok") == true
                                ) {
                                    wsBPingOk.countDown()
                                }
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                wsBFailed.set(true)
                            }
                        },
                    )
                assertTrue("Grant A WS must open and become ready", wsAReady.await(5_000L, TimeUnit.MILLISECONDS))
                assertTrue("Grant B WS must open and become ready", wsBReady.await(5_000L, TimeUnit.MILLISECONDS))

                val revoke =
                    client.revokeGrant(
                        grant = adminGrant,
                        expectedUserId = userId,
                        expectedDeviceId = deviceId,
                        expectedBotScope = botScope,
                        targetGrantId = grantA.grantId,
                        bumpGeneration = false,
                    )
                assertEquals(2, revoke.droppedTickets)

                // Open WS socket for grant A must drop immediately while grant B's WS stays responsive.
                assertTrue(
                    "Open WS for revoked grant A must close after TX_REVOKE_GRANT",
                    wsAClosed.await(5_000L, TimeUnit.MILLISECONDS),
                )
                assertTrue(
                    "Grant B WS must accept ping after revoking grant A",
                    wsB.send("""{"jsonrpc":"2.0","id":"ping-b","method":"ping","params":{}}"""),
                )
                assertTrue(
                    "Grant B WS must remain alive and reply to ping",
                    wsBPingOk.await(5_000L, TimeUnit.MILLISECONDS),
                )
                assertFalse("Grant B WS must not fail when grant A is revoked", wsBFailed.get())

                // Revoked grant A immediately gets HTTP 401 -> GatewayGrantExpired through PhoneAccess.
                accessA = PhoneAccess(start.home, start.port, staticTicketBinding(ticketA.ticketId))
                val profilesReq = Request.Builder().url(requireNotNull(phoneOrigin.resolve("/api/profiles"))).build()
                try {
                    accessA.client.newCall(profilesReq).execute().close()
                    fail("Revoked ticket A must be rejected with HTTP 401 / GatewayGrantExpired")
                } catch (_: GatewayGrantExpired) {
                    // Expected mapping of HTTP 401.
                }
                assertSecurityDenied("grant_revoked") {
                    client.issueTicket(grantA, userId, deviceId, botScope, socket = false)
                }

                // Wrong-mode ticket (WS ticket presented on HTTP) is also rejected with HTTP 401.
                wrongModeAccess = PhoneAccess(start.home, start.port, staticTicketBinding(wsTicketB.ticketId))
                try {
                    wrongModeAccess.client.newCall(profilesReq).execute().close()
                    fail("WebSocket ticket presented on HTTP must fail with HTTP 401 / GatewayGrantExpired")
                } catch (_: GatewayGrantExpired) {
                    // Expected mode mismatch rejection.
                }

                // Wrong-mode ticket (HTTP ticket with socket=false presented on /api/ws) must return HTTP 401.
                val httpWsDone = CountDownLatch(1)
                val httpWsOpened = AtomicBoolean(false)
                val httpWsCode = AtomicInteger(0)
                httpTicketWs =
                    wsClient.newWebSocket(
                        wsUpgradeRequest(wsUrl, ticketB.ticketId),
                        object : WebSocketListener() {
                            override fun onOpen(
                                webSocket: WebSocket,
                                response: Response,
                            ) {
                                httpWsOpened.set(true)
                                httpWsDone.countDown()
                            }

                            override fun onClosed(
                                webSocket: WebSocket,
                                code: Int,
                                reason: String,
                            ) {
                                httpWsDone.countDown()
                            }

                            override fun onFailure(
                                webSocket: WebSocket,
                                t: Throwable,
                                response: Response?,
                            ) {
                                httpWsCode.set(response?.code ?: -1)
                                httpWsDone.countDown()
                            }
                        },
                    )
                assertTrue("HTTP ticket WS probe must complete", httpWsDone.await(5_000L, TimeUnit.MILLISECONDS))
                assertFalse("HTTP ticket must not upgrade on /api/ws", httpWsOpened.get())
                assertEquals("HTTP ticket on /api/ws must be rejected with HTTP 401", 401, httpWsCode.get())

                val stats = client.gatewayStats(adminGrant, userId, deviceId, botScope)
                assertTrue("Gateway must stay alive after targeted grant revocation", stats.gatewayRunning)
                assertTrue("Expected revokedTicketRejects >= 2", stats.revokedTicketRejects >= 2)

                // Grant B continues serving HTTP requests on the exact same running gateway port.
                accessB = PhoneAccess(start.home, start.port, staticTicketBinding(ticketB.ticketId))
                val apiB = Api(context, accessB)
                val directory = withTimeout(15_000L) { apiB.nativeGateway.profileDirectory() }
                assertTrue(directory.profiles.contains("default"))
                assertEquals("default", directory.defaultProfile)
            } finally {
                wsA?.cancel()
                wsB?.cancel()
                httpTicketWs?.cancel()
                wsClient.dispatcher.cancelAll()
                wsClient.connectionPool.evictAll()
                wsClient.dispatcher.executorService.shutdown()
                accessA?.release()
                accessB?.release()
                wrongModeAccess?.release()
                client.close()
            }
        }

    @Test
    fun test07_stopCancelsInFlightTurnClosesStreamAndBlocksResume() =
        runBlocking {
            val probeBinderRef = AtomicReference<IBinder?>()
            val probeConnected = CountDownLatch(1)
            val probeConnection =
                object : ServiceConnection {
                    override fun onServiceConnected(
                        name: ComponentName?,
                        service: IBinder?,
                    ) {
                        probeBinderRef.set(service)
                        probeConnected.countDown()
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        probeBinderRef.set(null)
                    }
                }
            val intent =
                Intent().apply {
                    component = ComponentName(runtimePackage, StandaloneRuntimeProtocol.SERVICE_CLASS)
                }
            val probeBound = context.bindService(intent, probeConnection, Context.BIND_AUTO_CREATE)
            var access: PhoneAccess? = null
            val preStopGrant: RuntimeIpcGrant
            val postStopGeneration: Long
            try {
                assertTrue(probeBound)
                assertTrue(probeConnected.await(5_000L, TimeUnit.MILLISECONDS))
                val probeBinder = requireNotNull(probeBinderRef.get())

                val client = connectClient()
                try {
                    val liveGen = readLiveMinGeneration(client)
                    preStopGrant = makeGrant("grant-s2-slow-stop", generation = liveGen)
                    val start = client.startGateway(preStopGrant, userId, deviceId, botScope)
                    assertTrue(start.gatewayRunning)

                    val binding =
                        StandalonePhoneBinding(
                            bridge = client,
                            grantProvider = { preStopGrant },
                            expectedUserId = userId,
                            expectedDeviceId = deviceId,
                            expectedBotScope = botScope,
                        )
                    val onLostFired = AtomicBoolean(false)
                    binding.onLost = { onLostFired.set(true) }
                    access = PhoneAccess(start.home, start.port, binding)
                    val api = Api(context, access)

                    withTimeout(15_000L) { api.nativeGateway.profileDirectory() }
                    val connection = withTimeout(15_000L) { api.nativeGateway.open() }
                    val turn = LiveTurn()
                    val turnDeferred =
                        async {
                            try {
                                val key = Api.newIdempotencyKey()
                                val attached = attachNative(connection, null, key)
                                val checkpoint =
                                    NativeCheckpoint(
                                        attached.snapshot.getString("replay_epoch"),
                                        attached.snapshot.getLong("last_sequence"),
                                    )
                                val stream = NativeTurnStream(checkpoint)
                                turn.native = stream
                                Result.success(
                                    stream.read(
                                        connection,
                                        attached,
                                        turn,
                                        "SLOW_TURN verify active cancellation",
                                        key,
                                        false,
                                        checkpoint,
                                        save = { true },
                                    ),
                                )
                            } catch (failure: Exception) {
                                Result.failure(failure)
                            } finally {
                                connection.close()
                            }
                        }

                    withTimeout(15_000L) {
                        while (true) {
                            val liveStats = client.gatewayStats(preStopGrant, userId, deviceId, botScope)
                            if (liveStats.activeTurnCount >= 1 && turn.streamedText.contains("slow-start:")) {
                                break
                            }
                            delay(50L)
                        }
                    }

                    val stop = client.stop(preStopGrant, userId, deviceId, botScope)
                    assertTrue(stop.stopped)
                    assertTrue(stop.minGeneration > preStopGrant.revocationGeneration)
                    postStopGeneration = stop.minGeneration
                    assertEquals(RuntimeConnectionState.STOPPED, client.state())
                    assertFalse(binding.alive)
                    assertTrue("onLost must fire on stop()", onLostFired.get())

                    val turnOutcome = withTimeout(10_000L) { turnDeferred.await() }
                    assertTrue(
                        "In-flight slow turn must abort after TX_STOP, got $turnOutcome",
                        turnOutcome.isFailure,
                    )

                    val textRightAfterAbort = turn.streamedText
                    delay(500L)
                    assertEquals(
                        "Zero post-stop bytes/tokens allowed after abort",
                        textRightAfterAbort,
                        turn.streamedText,
                    )

                    try {
                        client.issueTicket(preStopGrant, userId, deviceId, botScope, socket = false)
                        fail("Stopped client must refuse new tickets without auto-resume")
                    } catch (_: IllegalStateException) {
                        // Expected fail-closed behavior.
                    }
                    try {
                        client.startGateway(preStopGrant, userId, deviceId, botScope)
                        fail("Stopped client must refuse startGateway without explicit reconnect")
                    } catch (_: IllegalStateException) {
                        // Expected fail-closed behavior.
                    }

                    assertSecurityDenied("generation_revoked") {
                        rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_ISSUE_TICKET, preStopGrant)
                    }

                    val postStopGrant = makeGrant("grant-s2-post-stop-stats", generation = postStopGeneration)
                    val postStats =
                        RuntimeGatewayStatsResponse.fromJsonString(
                            rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_GATEWAY_STATS, postStopGrant),
                        )
                    assertFalse("Gateway must be stopped after TX_STOP", postStats.gatewayRunning)
                    assertEquals(0, postStats.activeTurnCount)
                    assertTrue("Expected cancelledTurnCount >= 1", postStats.cancelledTurnCount >= 1)
                    assertTrue(postStats.stopped)
                    assertEquals(postStopGeneration, postStats.minGeneration)
                } finally {
                    access?.release()
                    client.close()
                }
            } finally {
                if (probeBound) {
                    try {
                        context.unbindService(probeConnection)
                    } catch (_: IllegalArgumentException) {
                        // Already unbound.
                    }
                }
            }

            // Fresh rebind still rejects pre-stop grants permanently.
            val rebound = connectClient()
            try {
                assertSecurityDenied("generation_revoked") {
                    rebound.issueTicket(preStopGrant, userId, deviceId, botScope, socket = false)
                }
                val freshGrant = makeGrant("grant-s2-after-stop-rebind", generation = postStopGeneration)
                val ping = rebound.ping(freshGrant, userId, deviceId, botScope)
                assertFalse(ping.stopped)
                assertEquals(postStopGeneration, ping.minGeneration)
            } finally {
                rebound.close()
            }
        }

    private fun wsUpgradeRequest(
        wsUrl: String,
        ticket: String,
    ): Request =
        Request
            .Builder()
            .url(wsUrl)
            .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.$ticket")
            .build()

    private fun staticTicketBinding(ticket: String): PhoneGatewayBinding =
        object : PhoneGatewayBinding {
            @Volatile override var onLost: (() -> Unit)? = null
            override val alive: Boolean = true

            override fun grant(socket: Boolean): String = ticket

            override fun sampleRelay(
                generation: String,
                subject: String,
                after: Long?,
            ): JSONObject = JSONObject().put("generation", generation).put("subject", subject)

            override suspend fun cancelStartup() = Unit

            override fun close() = Unit
        }

    private fun assertSecurityDenied(
        expectedReason: String,
        block: () -> Unit,
    ) {
        try {
            block()
            fail("Expected SecurityException containing '$expectedReason'")
        } catch (expected: SecurityException) {
            assertTrue(
                "Expected '$expectedReason' in '${expected.message}'",
                expected.message.orEmpty().contains(expectedReason),
            )
        }
    }

    private fun rawTransact(
        binder: IBinder,
        code: Int,
        grant: RuntimeIpcGrant,
    ): String {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(StandaloneRuntimeProtocol.DESCRIPTOR)
            data.writeString(grant.toJsonString())
            data.writeString(userId)
            data.writeString(deviceId)
            data.writeString(botScope)
            assertTrue(binder.transact(code, data, reply, 0))
            reply.readException()
            requireNotNull(reply.readString())
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private companion object {
        const val MAX_LIVE_GEN_PROBE = 1_073_741_824L

        @Volatile private var lastObservedMinGen = 0L
    }
}
