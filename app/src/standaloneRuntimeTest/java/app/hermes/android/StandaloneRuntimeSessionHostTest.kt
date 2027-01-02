package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.RelayRoute
import app.hermes.android.runtime.contract.RuntimeGatewayStartResponse
import app.hermes.android.runtime.contract.RuntimeGatewayStatsResponse
import app.hermes.android.runtime.contract.RuntimeHostEntry
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimePingResponse
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class StandaloneRuntimeSessionHostTest {
    private val home = "0123456789abcdef0123456789abcdef"
    private val apiKey = "sk-test-secret-stays-in-app-only"

    private fun apiProvider(): Provider =
        Provider(
            url = "https://model.invalid/v1".toHttpUrl(),
            model = "sample-model",
            key = apiKey,
            id = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            label = "Sample Provider",
        )

    private fun oauthProvider(): Provider =
        Provider(
            url = AccountProvider.Nous.url,
            model = "hermes-3",
            key = "",
            id = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            label = "Nous",
            account = AccountProvider.Nous,
        )

    private fun testContext(noBackupDir: File): Context =
        object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this

            override fun getNoBackupFilesDir(): File = noBackupDir
        }

    private class InMemoryPrefs(
        initialOptIn: Boolean = false,
        initialDeviceId: String = "device-host-test-01",
        initialMinGen: Long = 0L,
    ) : StandaloneRuntimePreferenceStore {
        private var optInValue = initialOptIn
        private val deviceIdValue = initialDeviceId
        private var minGenValue = initialMinGen

        override fun optIn(): Boolean = optInValue

        override fun setOptIn(enabled: Boolean) {
            optInValue = enabled
        }

        override fun deviceId(): String = deviceIdValue

        override fun minGeneration(): Long = minGenValue

        override fun recordMinGeneration(generation: Long) {
            if (generation > minGenValue) minGenValue = generation
        }
    }

    private class FakeRelayHandle(
        provider: Provider,
        override val port: Int = 45678,
        override val grant: String = "c".repeat(64),
    ) : StandaloneRuntimeRelayHandle {
        override val providerId: String = provider.id
        override val label: String = provider.label
        override val model: String = provider.model
        override val apiMode: String = provider.apiMode
        val closeCount = AtomicInteger(0)
        val closedLatch = CountDownLatch(1)

        override fun close() {
            closeCount.incrementAndGet()
            closedLatch.countDown()
        }
    }

    private class FakeClientHandle(
        private val home: String,
        private val liveMinGen: Long = 0L,
        private val stopNextMinGen: Long = 5L,
        private val startFailure: Throwable? = null,
        private val onBeforeStart: (() -> Unit)? = null,
        private val stopEnteredLatch: CountDownLatch? = null,
        private val stopGateLatch: CountDownLatch? = null,
    ) : StandaloneRuntimeClientHandle {
        var currentState: RuntimeConnectionState = RuntimeConnectionState.DISCONNECTED
        val lastStartConfig = AtomicReference<RuntimeStartConfig?>(null)
        val lastStopThread = AtomicReference<Thread?>(null)
        val stopCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val stoppedLatch = CountDownLatch(1)
        val probeAttempts = mutableListOf<Long>()
        override var onLost: (() -> Unit)? = null

        override fun state(): RuntimeConnectionState = currentState

        override fun connect(): Boolean {
            currentState = RuntimeConnectionState.CONNECTING
            return true
        }

        override fun awaitConnected(timeoutMs: Long): Boolean {
            currentState = RuntimeConnectionState.CONNECTED
            return true
        }

        override fun probeLiveMinGeneration(
            grantFactory: (grantId: String, generation: Long) -> RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            initialMinGeneration: Long,
        ): Long =
            probeMinGenerationStepping(
                initialMinGeneration = initialMinGeneration,
                grantFactory = grantFactory,
                pingCall = { probe ->
                    probeAttempts.add(probe.revocationGeneration)
                    if (probe.revocationGeneration < liveMinGen) {
                        throw SecurityException("Standalone runtime denied: generation_revoked")
                    }
                    RuntimePingResponse(10_201, 10_200, false, liveMinGen, 0)
                },
            )

        override fun issueTicket(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            socket: Boolean,
        ): RuntimeTicketResponse =
            RuntimeTicketResponse(
                ticketId = "d".repeat(64),
                grantId = grant.grantId,
                generation = grant.revocationGeneration,
                expiresAtEpochMs = grant.expiresAtEpochMs,
                serviceUid = 10_201,
                callingUid = 10_200,
                socket = socket,
            )

        override fun startGateway(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeGatewayStartResponse = startGateway(grant, expectedUserId, expectedDeviceId, expectedBotScope, null)

        override fun startGateway(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            startConfig: RuntimeStartConfig?,
        ): RuntimeGatewayStartResponse {
            onBeforeStart?.invoke()
            startFailure?.let { throw it }
            lastStartConfig.set(startConfig)
            return RuntimeGatewayStartResponse(23456, home, 10_201, true, 0)
        }

        override fun gatewayStats(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeGatewayStatsResponse = RuntimeGatewayStatsResponse(true, 0, 0, 0, 0, false, liveMinGen)

        override fun stop(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeStopResponse {
            lastStopThread.set(Thread.currentThread())
            stopCount.incrementAndGet()
            stopEnteredLatch?.countDown()
            stopGateLatch?.await(5, TimeUnit.SECONDS)
            currentState = RuntimeConnectionState.STOPPED
            stoppedLatch.countDown()
            onLost?.invoke()
            return RuntimeStopResponse(true, 0, maxOf(stopNextMinGen, grant.revocationGeneration + 1L), 10_201, 10_200)
        }

        override fun close() {
            closeCount.incrementAndGet()
            if (currentState != RuntimeConnectionState.STOPPED) {
                currentState = RuntimeConnectionState.DISCONNECTED
            }
        }

        fun simulateLoss() {
            currentState = RuntimeConnectionState.STOPPED
            onLost?.invoke()
        }
    }

    private fun expectStartFailure(
        expectedReason: String,
        block: suspend () -> Unit,
    ) = runBlocking {
        try {
            block()
            fail("Expected StandaloneRuntimeStartFailure($expectedReason)")
        } catch (actual: StandaloneRuntimeStartFailure) {
            assertEquals(expectedReason, actual.reason)
        }
    }

    @Test
    fun defaultsToOptOutAndFailsClosedForEveryPrecondition() {
        val dir = Files.createTempDirectory("standalone-host-precond").toFile()
        try {
            val ctx = testContext(dir)
            val prefs = InMemoryPrefs()
            var pkgStatus = StandaloneRuntimePackageStatus(installed = false, signatureTrusted = false)
            var providers: List<Provider> = emptyList()
            val relayCreated = AtomicBoolean(false)
            val host =
                StandaloneRuntimeSessionHost(
                    runtimePackage = "app.hermes.android.runtime.debug",
                    clientFactory = { _, _ -> FakeClientHandle(home) },
                    providersReader = { providers },
                    relayFactory = { p ->
                        relayCreated.set(true)
                        FakeRelayHandle(p)
                    },
                    packageInspector = { _, _ -> pkgStatus },
                    prefsStoreFactory = { prefs },
                )

            val initial = host.status(ctx)
            assertFalse(initial.optInEnabled)
            assertFalse(initial.packageInstalled)
            assertFalse(initial.signatureTrusted)
            assertFalse(initial.hasApiKeyProvider)
            assertFalse(initial.oauthOnlyProviders)
            assertFalse(initial.active)

            expectStartFailure(StandaloneRuntimeStartFailure.REASON_NOT_OPTED_IN) {
                host.startAndOpenAccess(ctx) {}
            }

            host.setOptIn(ctx, true)
            expectStartFailure(StandaloneRuntimeStartFailure.REASON_RUNTIME_NOT_INSTALLED) {
                host.startAndOpenAccess(ctx) {}
            }

            pkgStatus = StandaloneRuntimePackageStatus(installed = true, signatureTrusted = false)
            expectStartFailure(StandaloneRuntimeStartFailure.REASON_SIGNATURE_UNTRUSTED) {
                host.startAndOpenAccess(ctx) {}
            }

            pkgStatus = StandaloneRuntimePackageStatus(installed = true, signatureTrusted = true)
            expectStartFailure(StandaloneRuntimeStartFailure.REASON_NO_API_KEY_PROVIDER) {
                host.startAndOpenAccess(ctx) {}
            }

            providers = listOf(oauthProvider())
            val oauthStatus = host.status(ctx)
            assertFalse(oauthStatus.hasApiKeyProvider)
            assertTrue(oauthStatus.oauthOnlyProviders)
            expectStartFailure(StandaloneRuntimeStartFailure.REASON_OAUTH_ONLY_UNSUPPORTED) {
                host.startAndOpenAccess(ctx) {}
            }

            assertFalse("Relays must never be created when preconditions fail", relayCreated.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptVaultNeverCrashesStatusOrStart() {
        val dir = Files.createTempDirectory("standalone-host-vault").toFile()
        try {
            val ctx = testContext(dir)
            val prefs = InMemoryPrefs(initialOptIn = true)
            val host =
                StandaloneRuntimeSessionHost(
                    runtimePackage = "app.hermes.android.runtime.debug",
                    clientFactory = { _, _ -> FakeClientHandle(home) },
                    providersReader = { throw IllegalStateException("keystore unavailable") },
                    relayFactory = { p -> FakeRelayHandle(p) },
                    packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                    prefsStoreFactory = { prefs },
                )

            val status = host.status(ctx)
            assertFalse(status.hasApiKeyProvider)
            assertFalse(status.oauthOnlyProviders)
            expectStartFailure(StandaloneRuntimeStartFailure.REASON_NO_API_KEY_PROVIDER) {
                host.startAndOpenAccess(ctx) {}
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun startsWithSteppingProbeIsolatesSecretsAndSentinelAndStopsOffThread() =
        runBlocking {
            val dir = Files.createTempDirectory("standalone-host-ok").toFile()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val hermesHome = File(dir, "hermes-home").apply { mkdirs() }
                val sentinel = File(hermesHome, "personal-sentinel.txt")
                sentinel.writeText("do-not-copy-into-runtime")
                val prefs = InMemoryPrefs(initialOptIn = true, initialMinGen = 0L)
                val relay = FakeRelayHandle(apiProvider())
                val client = FakeClientHandle(home = home, liveMinGen = 5L, stopNextMinGen = 12L)
                val phases = mutableListOf<PhoneStartupPhase>()
                val host =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client },
                        providersReader = { listOf(apiProvider(), oauthProvider()) },
                        relayFactory = { relay },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )

                val access = host.startAndOpenAccess(testContext(dir)) { phases.add(it) }
                assertTrue(access.binding.isStandaloneRuntime)
                assertTrue(access.binding.alive)
                assertEquals(listOf(PhoneStartupPhase.BIND, PhoneStartupPhase.START), phases)
                assertEquals(listOf(0L, 1L, 2L, 4L, 8L), client.probeAttempts)
                assertEquals(5L, prefs.minGeneration())

                val cfg = requireNotNull(client.lastStartConfig.get())
                assertEquals(listOf(RuntimeHostEntry(host = "localhost", ip = "127.0.0.1")), cfg.hosts)
                assertEquals(1, cfg.profiles.size)
                assertFalse(cfg.toJsonString().contains(apiKey))
                assertFalse(cfg.toJsonString().contains("personal-sentinel"))
                assertEquals("do-not-copy-into-runtime", sentinel.readText())
                assertTrue(host.status(testContext(dir)).active)

                val callingThread = Thread.currentThread()
                host.stopActive(testContext(dir))
                assertFalse(access.binding.alive)
                assertTrue(client.stoppedLatch.await(5, TimeUnit.SECONDS))
                assertTrue(relay.closedLatch.await(5, TimeUnit.SECONDS))
                assertNotEquals(callingThread, client.lastStopThread.get())
                assertEquals(1, client.stopCount.get())
                assertEquals(1, relay.closeCount.get())
                assertEquals(12L, prefs.minGeneration())
                assertFalse(host.status(testContext(dir)).active)

                // Calling release/close after stop must not double-close relay.
                access.release()
                assertEquals(1, relay.closeCount.get())
            } finally {
                executor.shutdownNow()
                dir.deleteRecursively()
            }
        }

    @Test
    fun cleansUpRelaysOnCloseOnLostSetOptInFalseAndStartFailureOrCancel() =
        runBlocking {
            val dir = Files.createTempDirectory("standalone-host-cleanup").toFile()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val ctx = testContext(dir)
                val prefs = InMemoryPrefs(initialOptIn = true)

                // 1. Direct binding.close()
                val relay1 = FakeRelayHandle(apiProvider(), port = 45601)
                val client1 = FakeClientHandle(home)
                val host1 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client1 },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relay1 },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                val access1 = host1.startAndOpenAccess(ctx) {}
                access1.binding.close()
                assertEquals(1, relay1.closeCount.get())
                assertFalse(host1.status(ctx).active)

                // 2. Unexpected onLost runs cleanup exactly once, even with later close().
                val relay2 = FakeRelayHandle(apiProvider(), port = 45602)
                val client2 = FakeClientHandle(home)
                val host2 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client2 },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relay2 },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                val access2 = host2.startAndOpenAccess(ctx) {}
                val lostFired = AtomicBoolean(false)
                access2.binding.onLost = { lostFired.set(true) }
                client2.simulateLoss()
                assertTrue(lostFired.get())
                assertEquals(1, relay2.closeCount.get())
                access2.binding.close()
                assertEquals(1, relay2.closeCount.get())

                // 3. setOptIn(false) stops active session.
                val relay3 = FakeRelayHandle(apiProvider(), port = 45603)
                val client3 = FakeClientHandle(home)
                val host3 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client3 },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relay3 },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                host3.startAndOpenAccess(ctx) {}
                host3.setOptIn(ctx, false)
                assertTrue(client3.stoppedLatch.await(5, TimeUnit.SECONDS))
                assertTrue(relay3.closedLatch.await(5, TimeUnit.SECONDS))
                assertFalse(prefs.optIn())
                assertEquals(1, relay3.closeCount.get())

                // 4. Start failure closes relays and client.
                prefs.setOptIn(true)
                val relay4 = FakeRelayHandle(apiProvider(), port = 45604)
                val client4 = FakeClientHandle(home, startFailure = IllegalStateException("boom"))
                val host4 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client4 },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relay4 },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                expectStartFailure(StandaloneRuntimeStartFailure.REASON_START_FAILED) {
                    host4.startAndOpenAccess(ctx) {}
                }
                assertEquals(1, relay4.closeCount.get())
                assertEquals(1, client4.closeCount.get())

                // 5. Cancellation rethrows, sends TX_STOP, and closes relays and client.
                val relay5 = FakeRelayHandle(apiProvider(), port = 45605)
                val client5 = FakeClientHandle(home, startFailure = CancellationException("cancelled"))
                val host5 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client5 },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relay5 },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                try {
                    host5.startAndOpenAccess(ctx) {}
                    fail("Expected CancellationException")
                } catch (_: CancellationException) {
                    // Expected cancellation propagation.
                }
                assertEquals(1, client5.stopCount.get())
                assertEquals(1, relay5.closeCount.get())
                assertEquals(1, client5.closeCount.get())
                assertFalse(host5.status(ctx).active)
            } finally {
                executor.shutdownNow()
                dir.deleteRecursively()
            }
        }

    @Test
    fun stripsEmbeddedRouteStopsOnMidStartOptOutAndTracksInFlightStops() =
        runBlocking {
            val dir = Files.createTempDirectory("standalone-host-cr").toFile()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val ctx = testContext(dir)
                val embeddedRoute = RelayRoute(port = 41234, grant = "e".repeat(64))
                val providerWithRoute = apiProvider().copy(route = embeddedRoute)
                val seenRoute = AtomicReference<RelayRoute?>(embeddedRoute)
                val prefs = InMemoryPrefs(initialOptIn = true)

                // 1. Provider.route is stripped before relayFactory runs.
                val relay1 = FakeRelayHandle(providerWithRoute, port = 45611)
                val client1 = FakeClientHandle(home)
                val host1 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client1 },
                        providersReader = { listOf(providerWithRoute) },
                        relayFactory = { p ->
                            seenRoute.set(p.route)
                            relay1
                        },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                val access1 = host1.startAndOpenAccess(ctx) {}
                assertEquals(null, seenRoute.get())
                access1.binding.close()

                // 2. Opt-in flipped false mid-startGateway triggers TX_STOP + relay close + not_opted_in.
                val relay2 = FakeRelayHandle(apiProvider(), port = 45612)
                val client2 =
                    FakeClientHandle(
                        home = home,
                        onBeforeStart = { prefs.setOptIn(false) },
                    )
                val host2 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client2 },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relay2 },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                expectStartFailure(StandaloneRuntimeStartFailure.REASON_NOT_OPTED_IN) {
                    host2.startAndOpenAccess(ctx) {}
                }
                assertEquals(1, client2.stopCount.get())
                assertEquals(1, relay2.closeCount.get())
                assertEquals(1, client2.closeCount.get())
                assertFalse(host2.status(ctx).active)

                // 3. status().active stays true while stop executes in flight, then clears after awaitPendingStops().
                prefs.setOptIn(true)
                val stopEntered = CountDownLatch(1)
                val releaseStop = CountDownLatch(1)
                val relay3 = FakeRelayHandle(apiProvider(), port = 45613)
                val client3 =
                    FakeClientHandle(
                        home = home,
                        stopEnteredLatch = stopEntered,
                        stopGateLatch = releaseStop,
                    )
                val host3 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> client3 },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relay3 },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                host3.startAndOpenAccess(ctx) {}
                host3.stopActive(ctx)
                assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
                assertTrue("status().active must stay true while stop is in flight", host3.status(ctx).active)
                releaseStop.countDown()
                host3.awaitPendingStops()
                assertFalse(host3.status(ctx).active)
                assertEquals(1, relay3.closeCount.get())
                assertEquals(1, client3.stopCount.get())

                // 4. Standalone exit helper always preserves embedded :hermes login.
                assertTrue(shouldPreservePhoneLoginOnExit(preserveRequested = false, exitingStandalone = true))
                assertTrue(shouldPreservePhoneLoginOnExit(preserveRequested = true, exitingStandalone = true))
                assertTrue(shouldPreservePhoneLoginOnExit(preserveRequested = true, exitingStandalone = false))
                assertFalse(shouldPreservePhoneLoginOnExit(preserveRequested = false, exitingStandalone = false))
            } finally {
                executor.shutdownNow()
                dir.deleteRecursively()
            }
        }

    @Test
    fun rejectsDisableThenReenableAndStopsOnlyStaleAccessAndParsesGatewayXml() =
        runBlocking {
            val dir = Files.createTempDirectory("standalone-host-1970").toFile()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val ctx = testContext(dir)
                val prefs = InMemoryPrefs(initialOptIn = true)

                // 1. Disable -> re-enable mid-startGateway rejects stale start with REASON_STALE_SESSION.
                val relayStale = FakeRelayHandle(apiProvider(), port = 45621)
                lateinit var host1: StandaloneRuntimeSessionHost
                val clientStale =
                    FakeClientHandle(
                        home = home,
                        onBeforeStart = {
                            host1.setOptIn(ctx, false)
                            host1.setOptIn(ctx, true)
                        },
                    )
                host1 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> clientStale },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relayStale },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                val initialGen = host1.currentOptInGeneration()
                expectStartFailure(StandaloneRuntimeStartFailure.REASON_STALE_SESSION) {
                    host1.startAndOpenAccess(ctx, expectedOptInGeneration = initialGen) {}
                }
                assertEquals(1, clientStale.stopCount.get())
                assertEquals(1, relayStale.closeCount.get())
                assertFalse(host1.status(ctx).active)
                assertTrue("opt-in stayed re-enabled", prefs.optIn())

                // 2. stopSessionForAccess on a stale access never stops the newer active session.
                val relayOld = FakeRelayHandle(apiProvider(), port = 45622)
                val clientOld = FakeClientHandle(home)
                val relayNew = FakeRelayHandle(apiProvider(), port = 45623)
                val clientNew = FakeClientHandle(home)
                val clients = ArrayDeque(listOf(clientOld, clientNew))
                val relays = ArrayDeque(listOf(relayOld, relayNew))
                val host2 =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = "app.hermes.android.runtime.debug",
                        clientFactory = { _, _ -> clients.removeFirst() },
                        providersReader = { listOf(apiProvider()) },
                        relayFactory = { relays.removeFirst() },
                        packageInspector = { _, _ -> StandaloneRuntimePackageStatus(true, true) },
                        prefsStoreFactory = { prefs },
                        stopExecutor = executor,
                    )
                val staleAccess = host2.startAndOpenAccess(ctx) {}
                val newerAccess = host2.startAndOpenAccess(ctx) {}
                host2.awaitPendingStops()
                assertTrue(newerAccess.binding.alive)
                host2.stopSessionForAccess(ctx, staleAccess)
                host2.awaitPendingStops()
                assertTrue("newer active session must remain alive", newerAccess.binding.alive)
                assertTrue("newer active session must remain active", host2.status(ctx).active)
                assertEquals(0, clientNew.stopCount.get())
                assertEquals(0, relayNew.closeCount.get())

                // 3. stopSessionForAccess on the active access stops and clears it.
                host2.stopSessionForAccess(ctx, newerAccess)
                host2.awaitPendingStops()
                assertFalse(newerAccess.binding.alive)
                assertFalse(host2.status(ctx).active)
                assertEquals(1, clientNew.stopCount.get())
                assertEquals(1, relayNew.closeCount.get())

                // 4. parseSharedPrefsXml parses standard Android prefs XML and handles missing files.
                val missing = File(dir, "missing.xml")
                assertTrue(parseSharedPrefsXml(missing).isEmpty())
                val xml = File(dir, "gateway.xml")
                xml.writeText(
                    """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="home">$home</string>
    <string name="providers">abc&amp;def</string>
    <boolean name="apply_model_on_start" value="true" />
</map>
""",
                    Charsets.UTF_8,
                )
                val parsed = parseSharedPrefsXml(xml)
                assertEquals(home, parsed["home"])
                assertEquals("abc&def", parsed["providers"])
                assertEquals(true, parsed["apply_model_on_start"])
            } finally {
                executor.shutdownNow()
                dir.deleteRecursively()
            }
        }
}
