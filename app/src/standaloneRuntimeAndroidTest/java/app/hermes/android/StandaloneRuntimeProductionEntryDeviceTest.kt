package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.ProviderVault
import app.hermes.android.runtime.contract.RuntimeGatewayStartResponse
import app.hermes.android.runtime.contract.RuntimeGatewayStatsResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Dual-UID production entry instrumentation test (R2 Slice 4).
 *
 * Drives [StandaloneRuntimeSessionHost.startAndOpenAccess] end-to-end against the real `:runtime`
 * PRoot/Hermes `v1.1.2` engine with a mocked upstream model transport behind `:app`'s [ModelRelay],
 * verifies strict UID/storage separation from `:app`'s `noBackupFilesDir/hermes-home`, and proves
 * `stopActive()` executes `TX_STOP`, closes relays, advances generation, and rejects pre-stop grants.
 */
@RunWith(AndroidJUnit4::class)
class StandaloneRuntimeProductionEntryDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val runtimePackage =
        if (BuildConfig.DEBUG) {
            StandaloneRuntimeProtocol.DEBUG_RUNTIME_PACKAGE
        } else {
            StandaloneRuntimeProtocol.RUNTIME_PACKAGE
        }
    private val appOnlySyntheticKey = "sk-r2s4-app-only-key-do-not-leak"

    private class CapturingClientHandle(
        private val delegate: StandaloneRuntimeClient,
    ) : StandaloneRuntimeClientHandle {
        val lastStart = AtomicReference<RuntimeGatewayStartResponse?>(null)
        val lastStartConfig = AtomicReference<RuntimeStartConfig?>(null)
        val lastStop = AtomicReference<RuntimeStopResponse?>(null)
        override var onLost: (() -> Unit)?
            get() = delegate.onLost
            set(value) {
                delegate.onLost = value
            }

        override fun connect(): Boolean = delegate.connect()

        override fun awaitConnected(timeoutMs: Long): Boolean = delegate.awaitConnected(timeoutMs)

        override fun probeLiveMinGeneration(
            grantFactory: (grantId: String, generation: Long) -> RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            initialMinGeneration: Long,
        ): Long =
            delegate.probeLiveMinGeneration(
                grantFactory = grantFactory,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                initialMinGeneration = initialMinGeneration,
            )

        override fun state(): RuntimeConnectionState = delegate.state()

        override fun issueTicket(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            socket: Boolean,
        ): RuntimeTicketResponse = delegate.issueTicket(grant, expectedUserId, expectedDeviceId, expectedBotScope, socket)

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
            lastStartConfig.set(startConfig)
            return delegate
                .startGateway(grant, expectedUserId, expectedDeviceId, expectedBotScope, startConfig)
                .also(lastStart::set)
        }

        override fun gatewayStats(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeGatewayStatsResponse = delegate.gatewayStats(grant, expectedUserId, expectedDeviceId, expectedBotScope)

        override fun stop(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeStopResponse =
            delegate
                .stop(grant, expectedUserId, expectedDeviceId, expectedBotScope)
                .also(lastStop::set)

        override fun close() = delegate.close()
    }

    private fun mockModelTransport(
        sawTurnPrompt: AtomicBoolean,
        sawAppOnlyBearer: AtomicBoolean,
        expectedPrompt: String = "prod-entry-turn-check",
        replyText: String = "prod-entry-ok",
        inflightPrompt: String? = null,
        inflightPromptCount: AtomicInteger? = null,
        inflightEnteredLatch: CountDownLatch? = null,
        releaseInflightLatch: CountDownLatch? = null,
    ): OkHttpClient =
        OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
            .retryOnConnectionFailure(false)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "model.invalid")
                if (request.header("Authorization") == "Bearer $appOnlySyntheticKey") {
                    sawAppOnlyBearer.set(true)
                }
                val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                val stream = body.isNotEmpty() && JSONObject(body).optBoolean("stream")
                if (body.contains(expectedPrompt)) {
                    sawTurnPrompt.set(true)
                }
                val isInflight =
                    inflightPrompt != null &&
                        request.method == "POST" &&
                        stream &&
                        body.contains(inflightPrompt)
                if (isInflight) {
                    inflightPromptCount?.incrementAndGet()
                    inflightEnteredLatch?.countDown()
                    releaseInflightLatch?.await(180_000L, TimeUnit.MILLISECONDS)
                }
                val activeReply = if (isInflight) "crash-inflight-should-never-complete" else replyText
                val type = if (stream) "text/event-stream" else "application/json"
                val chunkContent =
                    """{"id":"chatcmpl-prod","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,""" +
                        """"delta":{"role":"assistant","content":"$activeReply"},""" +
                        """"finish_reason":null}]}"""
                val chunkStop =
                    """{"id":"chatcmpl-prod","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
                val okJson =
                    """{"id":"chatcmpl-prod","object":"chat.completion","created":1,"model":"sample",""" +
                        """"choices":[{"index":0,"message":{"role":"assistant","content":"$activeReply"},""" +
                        """"finish_reason":"stop"}]}"""
                val payload =
                    when {
                        request.method == "GET" -> """{"object":"list","data":[{"id":"sample","object":"model"}]}"""
                        stream -> listOf(chunkContent, chunkStop, "[DONE]").joinToString("") { "data: $it\n\n" }
                        else -> okJson
                    }
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", type)
                    .body(payload.toResponseBody(type.toMediaType()))
                    .build()
            }.build()

    @Test
    fun productionHostStartsRealEngineIsolatesStorageAndStopsCleanly() =
        runBlocking {
            val prefs =
                context.getSharedPreferences(
                    SharedPreferencesStandaloneRuntimePrefs.PREFS_NAME,
                    Context.MODE_PRIVATE,
                )
            prefs.edit(commit = true) { clear() }

            val hermesHomeDir = File(context.noBackupFilesDir, "hermes-home")
            val hermesHomeExisted = hermesHomeDir.exists()
            val sentinelFile = File(hermesHomeDir, "personal-sentinel.txt")
            val sentinelExisted = sentinelFile.exists()
            val sentinelBackup = if (sentinelExisted) sentinelFile.readText() else null
            val sentinelToken = "sentinel-do-not-copy-${UUID.randomUUID()}"
            hermesHomeDir.mkdirs()
            sentinelFile.writeText(sentinelToken)

            val sawTurnPrompt = AtomicBoolean(false)
            val sawAppOnlyBearer = AtomicBoolean(false)
            val modelTransport = mockModelTransport(sawTurnPrompt, sawAppOnlyBearer)
            val provider =
                Provider(
                    url = "https://model.invalid/v1".toHttpUrl(),
                    model = "sample",
                    key = appOnlySyntheticKey,
                    label = "Sample",
                )
            val relayClosed = AtomicBoolean(false)
            val relayClosedLatch = CountDownLatch(1)
            val clientRef = AtomicReference<CapturingClientHandle?>()
            val rawClientRef = AtomicReference<StandaloneRuntimeClient?>()
            val rawRelayRef = AtomicReference<ModelRelay?>()

            val host =
                StandaloneRuntimeSessionHost(
                    runtimePackage = runtimePackage,
                    clientFactory = { ctx, pkg ->
                        val raw = StandaloneRuntimeClient(ctx, runtimePackage = pkg)
                        rawClientRef.set(raw)
                        CapturingClientHandle(raw).also(clientRef::set)
                    },
                    providersReader = { listOf(provider) },
                    relayFactory = { p ->
                        val relay = ModelRelay(p, modelTransport).also(rawRelayRef::set)
                        val delegate = ModelRelayHandle(relay, p)
                        object : StandaloneRuntimeRelayHandle by delegate {
                            override fun close() {
                                relayClosed.set(true)
                                relayClosedLatch.countDown()
                                delegate.close()
                            }
                        }
                    },
                )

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
            val bindIntent =
                Intent().apply {
                    component = ComponentName(runtimePackage, StandaloneRuntimeProtocol.SERVICE_CLASS)
                }
            var probeBound = context.bindService(bindIntent, probeConnection, Context.BIND_AUTO_CREATE)
            var access: PhoneAccess? = null
            var hostBRef: StandaloneRuntimeSessionHost? = null
            var scopeARef: AccountStorageScope? = null
            var sessionSlotARef: String? = null
            try {
                assertTrue("Probe bindService must succeed", probeBound)
                assertTrue("Probe must connect", probeConnected.await(5_000L, TimeUnit.MILLISECONDS))
                val probeBinder = requireNotNull(probeBinderRef.get())

                // Default opt-in is false and start fails closed.
                assertFalse(host.status(context).optInEnabled)
                try {
                    host.startAndOpenAccess(context) {}
                    fail("Expected not_opted_in failure before opting in")
                } catch (expected: StandaloneRuntimeStartFailure) {
                    assertEquals(StandaloneRuntimeStartFailure.REASON_NOT_OPTED_IN, expected.reason)
                }

                host.setOptIn(context, true)
                val readyStatus = host.status(context)
                assertTrue(readyStatus.optInEnabled)
                assertTrue(readyStatus.packageInstalled)
                assertTrue(readyStatus.signatureTrusted)
                assertTrue(readyStatus.hasApiKeyProvider)

                val embeddedVaultInstance = ProviderVault(context).instance
                val opened =
                    withTimeout(320_000L) {
                        host.startAndOpenAccess(context) {}
                    }
                access = opened
                val capturing = requireNotNull(clientRef.get())
                val start = requireNotNull(capturing.lastStart.get())
                val startConfig = requireNotNull(capturing.lastStartConfig.get())
                val runtimeAppInfo =
                    context.packageManager.getApplicationInfo(
                        runtimePackage,
                        PackageManager.ApplicationInfoFlags.of(0L),
                    )
                val runtimeUid = runtimeAppInfo.uid
                assertNotEquals("RT_UID must differ from APP_UID", Process.myUid(), runtimeUid)
                assertEquals(runtimeUid, start.serviceUid)
                assertTrue(PhoneProtocol.instance.matches(start.home))
                assertNotEquals("Standalone home must differ from embedded vault instance", embeddedVaultInstance, start.home)
                assertTrue(opened.binding.isStandaloneRuntime)
                assertTrue(opened.binding.alive)
                assertFalse(startConfig.toJsonString().contains(appOnlySyntheticKey))
                assertFalse(startConfig.toJsonString().contains(sentinelToken))
                assertEquals(sentinelToken, sentinelFile.readText())

                val api = Api(context, opened)
                val directory = withTimeout(90_000L) { api.nativeGateway.profileDirectory() }
                assertTrue(directory.profiles.contains("default"))
                val identityA = requireNotNull(api.identity)
                val scopeA = AccountStorageScope.forAccount(phoneOrigin, identityA).also { scopeARef = it }
                val draftValue = "draft-${UUID.randomUUID()}"
                val homeA1 = start.home
                val sessionIdA: String
                val connection = withTimeout(60_000L) { api.nativeGateway.open() }
                try {
                    val key = Api.newIdempotencyKey()
                    val attached = withTimeout(60_000L) { attachNative(connection, null, key) }
                    val checkpoint =
                        NativeCheckpoint(
                            attached.snapshot.getString("replay_epoch"),
                            attached.snapshot.getLong("last_sequence"),
                        )
                    val stream = NativeTurnStream(checkpoint)
                    val turn = LiveTurn().apply { native = stream }
                    val completion =
                        withTimeout(180_000L) {
                            stream.read(
                                connection,
                                attached,
                                turn,
                                "prod-entry-turn-check",
                                key,
                                false,
                                checkpoint,
                                save = { true },
                            )
                        }
                    assertEquals("completed", completion.status)
                    assertTrue("ModelRelay did not receive prompt", sawTurnPrompt.get())
                    assertTrue("ModelRelay did not attach app-only key", sawAppOnlyBearer.get())
                    assertEquals("prod-entry-ok", turn.streamedText.trim())
                    sessionIdA = attached.storedSessionId
                    assertTrue("Persisted sessionIdA must be non-blank", sessionIdA.isNotBlank())
                } finally {
                    connection.close()
                }
                val sessionSlotA = localSessionSlot("default", sessionIdA, false).also { sessionSlotARef = it }
                val draftStoreA1 = ComposerDraftStore(context, scopeA)
                assertTrue(
                    "Production ComposerDraftStore.save must persist draft",
                    draftStoreA1.save(sessionSlotA, ComposerQueue(), draftValue),
                )
                assertEquals(draftValue, draftStoreA1.read(sessionSlotA))
                assertTrue(draftStoreA1.hasStoredDraft(sessionSlotA, "default"))

                val prefStore = SharedPreferencesStandaloneRuntimePrefs(prefs)
                val deviceId = prefStore.deviceId()
                val preStopGen = prefStore.minGeneration()
                val preStopGrant =
                    makeGrant(
                        grantId = "grant-r2s4-pre-stop",
                        deviceId = deviceId,
                        generation = preStopGen,
                    )

                host.stopActive(context)
                assertTrue("ModelRelay must close after stopActive", relayClosedLatch.await(30_000L, TimeUnit.MILLISECONDS))
                assertTrue(relayClosed.get())
                withTimeout(30_000L) {
                    while (capturing.state() != RuntimeConnectionState.STOPPED || capturing.lastStop.get() == null) {
                        delay(50L)
                    }
                }
                assertFalse(opened.binding.alive)
                val stopResponse = requireNotNull(capturing.lastStop.get())
                assertTrue(stopResponse.stopped)
                assertTrue(stopResponse.minGeneration > preStopGen)
                withTimeout(10_000L) {
                    while (prefStore.minGeneration() < stopResponse.minGeneration) {
                        delay(25L)
                    }
                }
                assertEquals(stopResponse.minGeneration, prefStore.minGeneration())

                assertSecurityDenied("generation_revoked") {
                    rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_ISSUE_TICKET, deviceId, preStopGrant)
                }

                val postStopGrant =
                    makeGrant(
                        grantId = "grant-r2s4-post-stop",
                        deviceId = deviceId,
                        generation = stopResponse.minGeneration,
                    )
                val postStats =
                    RuntimeGatewayStatsResponse.fromJsonString(
                        rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_GATEWAY_STATS, deviceId, postStopGrant),
                    )
                assertFalse(postStats.gatewayRunning)
                assertTrue(postStats.stopped)
                assertEquals(stopResponse.minGeneration, postStats.minGeneration)
                assertEquals(0, postStats.activeTurnCount)

                val rebound = StandaloneRuntimeClient(context, runtimePackage = runtimePackage)
                try {
                    assertTrue(rebound.connect())
                    assertTrue(rebound.awaitConnected(5_000L))
                    val probedLive =
                        rebound.probeLiveMinGeneration(
                            grantFactory = { id, gen ->
                                makeGrant(
                                    grantId = id,
                                    deviceId = deviceId,
                                    generation = gen,
                                    ops = listOf(RuntimeOperation.PING),
                                )
                            },
                            expectedUserId = StandaloneRuntimeSessionHost.DEFAULT_USER_ID,
                            expectedDeviceId = deviceId,
                            expectedBotScope = StandaloneRuntimeSessionHost.DEFAULT_BOT_SCOPE,
                            initialMinGeneration = prefStore.minGeneration(),
                        )
                    assertEquals(stopResponse.minGeneration, probedLive)
                } finally {
                    rebound.close()
                }
                // Release probe binding so StandaloneRuntimeService tears down cleanly before restarting A / starting B.
                if (probeBound) {
                    try {
                        context.unbindService(probeConnection)
                    } catch (_: IllegalArgumentException) {
                        // Already unbound.
                    }
                    probeBound = false
                }

                // Restart for same authorized device identity A: home id and ComposerDraftStore slot must match.
                val restartedA =
                    withTimeout(320_000L) {
                        host.startAndOpenAccess(context) {}
                    }
                access = restartedA
                val homeA2 = requireNotNull(clientRef.get()?.lastStart?.get()).home
                assertEquals("Restarting same authorized device identity must preserve gatewayHome", homeA1, homeA2)
                val apiA2 = Api(context, restartedA)
                val scopeA2 = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(apiA2.identity))
                assertEquals(scopeA.key, scopeA2.key)
                val draftStoreA2 = ComposerDraftStore(context, scopeA2)
                assertEquals(draftValue, draftStoreA2.read(sessionSlotA))
                assertTrue(draftStoreA2.hasStoredDraft(sessionSlotA, "default"))

                host.stopActive(context)
                host.awaitPendingStops()
                access?.release()
                access = null

                // Another device identity (different deviceId, same standalone-local user) must be isolated.
                val deviceIdB = "device-b-${UUID.randomUUID().toString().replace("-", "").take(16)}"
                val prefsB =
                    object : StandaloneRuntimePreferenceStore by prefStore {
                        override fun deviceId(): String = deviceIdB
                    }
                val hostB =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = runtimePackage,
                        clientFactory = { ctx, pkg ->
                            val raw = StandaloneRuntimeClient(ctx, runtimePackage = pkg)
                            rawClientRef.set(raw)
                            CapturingClientHandle(raw).also(clientRef::set)
                        },
                        providersReader = { listOf(provider) },
                        relayFactory = { p ->
                            val relay = ModelRelay(p, modelTransport).also(rawRelayRef::set)
                            ModelRelayHandle(relay, p)
                        },
                        prefsStoreFactory = { prefsB },
                    ).also { hostBRef = it }
                val openedB =
                    withTimeout(320_000L) {
                        hostB.startAndOpenAccess(context) {}
                    }
                access = openedB
                val homeB = requireNotNull(clientRef.get()?.lastStart?.get()).home
                assertNotEquals("Another device identity must receive a distinct gatewayHome", homeA1, homeB)
                val scopeB = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(Api(context, openedB).identity))
                assertNotEquals(scopeA.key, scopeB.key)
                val draftStoreB = ComposerDraftStore(context, scopeB)
                assertEquals("", draftStoreB.read(sessionSlotA))
                assertFalse(draftStoreB.hasStoredDraft(sessionSlotA, "default"))
                hostB.stopActive(context)
                hostB.awaitPendingStops()
                access?.release()
                access = null
            } finally {
                hostBRef?.stopActive(context)
                hostBRef?.awaitPendingStops()
                host.stopActive(context)
                host.awaitPendingStops()
                access?.release()
                sessionSlotARef?.let { slot ->
                    scopeARef?.let { scope -> ComposerDraftStore(context, scope).save(slot, ComposerQueue(), "") }
                }
                rawClientRef.get()?.close()
                rawRelayRef.get()?.close()
                modelTransport.connectionPool.evictAll()
                modelTransport.dispatcher.executorService.shutdown()
                if (probeBound) {
                    try {
                        context.unbindService(probeConnection)
                    } catch (_: IllegalArgumentException) {
                        // Already unbound.
                    }
                }
                if (sentinelExisted && sentinelBackup != null) {
                    sentinelFile.writeText(sentinelBackup)
                } else {
                    sentinelFile.delete()
                }
                if (!hermesHomeExisted && hermesHomeDir.list().isNullOrEmpty()) {
                    hermesHomeDir.delete()
                }
                prefs.edit(commit = true) { clear() }
            }
        }

    /**
     * Kills only the `:runtime` OS process (`am force-stop $runtimePackage`) while `:app` remains
     * alive (does not simulate main `:app` process death), verifies production [ComposerDraftStore]
     * + [localSessionSlot] draft and history recovery without auto-resume, and checks isolation
     * against another device identity (`deviceIdB`, same `standalone-local` user; does not claim
     * a real user-account switch).
     */
    @Test
    fun realRuntimeProcessDeathPreservesSameIdentityDataDraftsBlocksAutoResumeAndIsolatesOtherDeviceIdentity() =
        runBlocking {
            val prefs =
                context.getSharedPreferences(
                    SharedPreferencesStandaloneRuntimePrefs.PREFS_NAME,
                    Context.MODE_PRIVATE,
                )
            prefs.edit(commit = true) { clear() }

            val hermesHomeDir = File(context.noBackupFilesDir, "hermes-home")
            val hermesHomeExisted = hermesHomeDir.exists()
            val sentinelFile = File(hermesHomeDir, "personal-sentinel.txt")
            val sentinelExisted = sentinelFile.exists()
            val sentinelBackup = if (sentinelExisted) sentinelFile.readText() else null
            val sentinelToken = "sentinel-crash-do-not-copy-${UUID.randomUUID()}"
            hermesHomeDir.mkdirs()
            sentinelFile.writeText(sentinelToken)

            val sawSeedPrompt = AtomicBoolean(false)
            val sawAppOnlyBearer = AtomicBoolean(false)
            val inflightPrompt = "crash-inflight-do-not-resume"
            val inflightPromptCount = AtomicInteger(0)
            val inflightEnteredLatch = CountDownLatch(1)
            val releaseInflightLatch = CountDownLatch(1)
            val modelTransport =
                mockModelTransport(
                    sawTurnPrompt = sawSeedPrompt,
                    sawAppOnlyBearer = sawAppOnlyBearer,
                    expectedPrompt = "crash-seed-turn-check",
                    replyText = "crash-seed-ok",
                    inflightPrompt = inflightPrompt,
                    inflightPromptCount = inflightPromptCount,
                    inflightEnteredLatch = inflightEnteredLatch,
                    releaseInflightLatch = releaseInflightLatch,
                )
            val provider =
                Provider(
                    url = "https://model.invalid/v1".toHttpUrl(),
                    model = "sample",
                    key = appOnlySyntheticKey,
                    label = "Sample",
                )
            val clientRef = AtomicReference<CapturingClientHandle?>()
            val rawClientRef = AtomicReference<StandaloneRuntimeClient?>()
            val rawRelayRef = AtomicReference<ModelRelay?>()

            val hostA =
                StandaloneRuntimeSessionHost(
                    runtimePackage = runtimePackage,
                    clientFactory = { ctx, pkg ->
                        val raw = StandaloneRuntimeClient(ctx, runtimePackage = pkg)
                        rawClientRef.set(raw)
                        CapturingClientHandle(raw).also(clientRef::set)
                    },
                    providersReader = { listOf(provider) },
                    relayFactory = { p ->
                        val relay = ModelRelay(p, modelTransport).also(rawRelayRef::set)
                        ModelRelayHandle(relay, p)
                    },
                )

            var access: PhoneAccess? = null
            var hostBRef: StandaloneRuntimeSessionHost? = null
            var scopeARef: AccountStorageScope? = null
            var sessionSlotARef: String? = null
            var inflightJob: Deferred<Result<NativeCompletion>>? = null
            try {
                hostA.setOptIn(context, true)
                val opened =
                    withTimeout(320_000L) {
                        hostA.startAndOpenAccess(context) {}
                    }
                access = opened
                val startA1 = requireNotNull(clientRef.get()?.lastStart?.get())
                val runtimeAppInfo =
                    context.packageManager.getApplicationInfo(
                        runtimePackage,
                        PackageManager.ApplicationInfoFlags.of(0L),
                    )
                val runtimeUid = runtimeAppInfo.uid
                assertNotEquals("RT_UID must differ from APP_UID", Process.myUid(), runtimeUid)
                assertEquals(runtimeUid, startA1.serviceUid)
                assertTrue(PhoneProtocol.instance.matches(startA1.home))
                val homeA1 = startA1.home
                val rtPid1 = findRuntimePid()
                assertTrue(
                    "Expected positive runtime PID before force-stop (got $rtPid1)",
                    rtPid1 != null && rtPid1 > 0,
                )

                val apiA1 = Api(context, opened)
                val directoryA1 = withTimeout(90_000L) { apiA1.nativeGateway.profileDirectory() }
                assertTrue(directoryA1.profiles.contains("default"))
                val identityA = requireNotNull(apiA1.identity)
                val scopeA = AccountStorageScope.forAccount(phoneOrigin, identityA).also { scopeARef = it }

                val sessionIdA: String
                val seedConn = withTimeout(60_000L) { apiA1.nativeGateway.open() }
                try {
                    val key = Api.newIdempotencyKey()
                    val attached = withTimeout(60_000L) { attachNative(seedConn, null, key) }
                    val checkpoint =
                        NativeCheckpoint(
                            attached.snapshot.getString("replay_epoch"),
                            attached.snapshot.getLong("last_sequence"),
                        )
                    val stream = NativeTurnStream(checkpoint)
                    val turn = LiveTurn().apply { native = stream }
                    val completion =
                        withTimeout(180_000L) {
                            stream.read(
                                seedConn,
                                attached,
                                turn,
                                "crash-seed-turn-check",
                                key,
                                false,
                                checkpoint,
                                save = { true },
                            )
                        }
                    assertEquals("completed", completion.status)
                    assertTrue("ModelRelay did not receive seed prompt", sawSeedPrompt.get())
                    assertTrue("ModelRelay did not attach app-only key", sawAppOnlyBearer.get())
                    assertEquals("crash-seed-ok", turn.streamedText.trim())
                    sessionIdA = attached.storedSessionId
                    assertTrue("Persisted sessionIdA must be non-blank", sessionIdA.isNotBlank())
                } finally {
                    seedConn.close()
                }
                val sessionSlotA = localSessionSlot("default", sessionIdA, false).also { sessionSlotARef = it }
                val draftValue = "crash-draft-${UUID.randomUUID()}"
                val draftStoreA1 = ComposerDraftStore(context, scopeA)
                assertTrue(
                    "Production ComposerDraftStore.save must persist draft",
                    draftStoreA1.save(sessionSlotA, ComposerQueue(), draftValue),
                )
                assertEquals(draftValue, draftStoreA1.read(sessionSlotA))
                assertTrue(draftStoreA1.hasStoredDraft(sessionSlotA, "default"))

                val onLostFired = CountDownLatch(1)
                opened.binding.onLost = { onLostFired.countDown() }

                val inflightConn = withTimeout(60_000L) { apiA1.nativeGateway.open() }
                val inflightTurn = LiveTurn()
                val inflightDeferred =
                    async(Dispatchers.IO) {
                        try {
                            val key = Api.newIdempotencyKey()
                            val attached = withTimeout(60_000L) { attachNative(inflightConn, null, key) }
                            val checkpoint =
                                NativeCheckpoint(
                                    attached.snapshot.getString("replay_epoch"),
                                    attached.snapshot.getLong("last_sequence"),
                                )
                            val stream = NativeTurnStream(checkpoint)
                            inflightTurn.native = stream
                            Result.success(
                                stream.read(
                                    inflightConn,
                                    attached,
                                    inflightTurn,
                                    inflightPrompt,
                                    key,
                                    false,
                                    checkpoint,
                                    save = { true },
                                ),
                            )
                        } catch (cancelled: CancellationException) {
                            Result.failure(cancelled)
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        } finally {
                            inflightConn.close()
                        }
                    }.also { inflightJob = it }

                assertTrue(
                    "In-flight turn must reach ModelRelay before force-stop",
                    inflightEnteredLatch.await(120_000L, TimeUnit.MILLISECONDS),
                )
                assertEquals(1, inflightPromptCount.get())
                assertFalse("In-flight turn must still be running before force-stop", inflightDeferred.isCompleted)

                runShellCommand("am force-stop $runtimePackage")
                withTimeout(15_000L) {
                    while (findRuntimePid() != null) {
                        delay(50L)
                    }
                }
                assertTrue("onLost must fire after force-stop", onLostFired.await(15_000L, TimeUnit.MILLISECONDS))
                assertFalse("binding.alive must be false after force-stop", opened.binding.alive)
                assertFalse("hostA.status.active must be false after force-stop", hostA.status(context).active)
                val inflightOutcome = withTimeout(30_000L) { inflightDeferred.await() }
                assertTrue(
                    "In-flight turn must fail or cancel after process death (got $inflightOutcome)",
                    inflightOutcome.isFailure || inflightOutcome.getOrNull()?.status != "completed",
                )
                releaseInflightLatch.countDown()
                delay(2_000L)
                assertEquals(
                    "Killed turn must not auto-retry or auto-resume after process death",
                    1,
                    inflightPromptCount.get(),
                )
                assertNull("Runtime process must not auto-respawn after force-stop", findRuntimePid())
                access?.release()
                access = null

                // Explicitly restart the same authorized device identity A in a new :runtime OS process.
                val restartedA =
                    withTimeout(320_000L) {
                        hostA.startAndOpenAccess(context) {}
                    }
                access = restartedA
                val rtPid2 = findRuntimePid()
                assertTrue(
                    "Expected a new positive runtime PID after restart (rtPid1=$rtPid1, rtPid2=$rtPid2)",
                    rtPid2 != null && rtPid2 > 0 && rtPid2 != rtPid1,
                )
                val homeA2 = requireNotNull(clientRef.get()?.lastStart?.get()).home
                assertEquals("Restarting same device identity must reload KEY_HOME_SALT and preserve home", homeA1, homeA2)
                val apiA2 = Api(context, restartedA)
                val scopeA2 = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(apiA2.identity))
                assertEquals(scopeA.key, scopeA2.key)
                val draftStoreA2 = ComposerDraftStore(context, scopeA2)
                assertEquals(draftValue, draftStoreA2.read(sessionSlotA))
                assertTrue(draftStoreA2.hasStoredDraft(sessionSlotA, "default"))

                val directoryA2 = withTimeout(90_000L) { apiA2.nativeGateway.profileDirectory() }
                assertTrue(directoryA2.profiles.contains("default"))
                val listedA2 =
                    withTimeout(60_000L) {
                        apiA2.loadHistoryDirectory("default", DirectoryArchivedMode.INCLUDE)
                    }
                assertNull("Session directory load failed for restarted identity A", listedA2.error())
                val sessionsA2 = listedA2.page.getOrThrow()
                val expectedSessionKeyA = profileSessionKey("default", sessionIdA)
                assertTrue(
                    "Restarted identity A must still list persisted session $sessionIdA",
                    sessionsA2.any { row ->
                        expectedSessionKeyA in row.allKnownKeys() || row.storedSessionId.rawSessionId() == sessionIdA
                    },
                )
                val historyA2 = withTimeout(60_000L) { apiA2.getSessionMessagesOutcome(sessionIdA, "default") }
                assertTrue(
                    "Restarted identity A must read persisted session messages",
                    historyA2 is SessionMessagesOutcome.Success,
                )
                val messagesA2 = (historyA2 as SessionMessagesOutcome.Success).messages
                assertTrue(messagesA2.any { it.role == "user" && it.content.contains("crash-seed-turn-check") })
                assertTrue(messagesA2.any { it.role == "assistant" && it.content.contains("crash-seed-ok") })
                delay(1_000L)
                assertEquals(
                    "Restarting same identity must never auto-resume killed in-flight turn",
                    1,
                    inflightPromptCount.get(),
                )
                assertEquals(sentinelToken, sentinelFile.readText())

                val prefStore = SharedPreferencesStandaloneRuntimePrefs(prefs)
                val deviceIdA = prefStore.deviceId()
                hostA.stopActive(context)
                hostA.awaitPendingStops()
                access?.release()
                access = null

                // Another device identity B (different deviceId, same standalone-local user) must get a distinct home, draft scope, and session list without sessionIdA.
                val deviceIdB = "device-b-${UUID.randomUUID().toString().replace("-", "").take(16)}"
                assertNotEquals(deviceIdA, deviceIdB)
                val prefsB =
                    object : StandaloneRuntimePreferenceStore by prefStore {
                        override fun deviceId(): String = deviceIdB
                    }
                val hostB =
                    StandaloneRuntimeSessionHost(
                        runtimePackage = runtimePackage,
                        clientFactory = { ctx, pkg ->
                            val raw = StandaloneRuntimeClient(ctx, runtimePackage = pkg)
                            rawClientRef.set(raw)
                            CapturingClientHandle(raw).also(clientRef::set)
                        },
                        providersReader = { listOf(provider) },
                        relayFactory = { p ->
                            val relay = ModelRelay(p, modelTransport).also(rawRelayRef::set)
                            ModelRelayHandle(relay, p)
                        },
                        prefsStoreFactory = { prefsB },
                    ).also { hostBRef = it }
                val openedB =
                    withTimeout(320_000L) {
                        hostB.startAndOpenAccess(context) {}
                    }
                access = openedB
                val homeB = requireNotNull(clientRef.get()?.lastStart?.get()).home
                assertNotEquals("Another device identity must receive a distinct gatewayHome", homeA1, homeB)
                val apiB = Api(context, openedB)
                val scopeB = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(apiB.identity))
                assertNotEquals(scopeA.key, scopeB.key)
                val draftStoreB = ComposerDraftStore(context, scopeB)
                assertEquals("", draftStoreB.read(sessionSlotA))
                assertFalse(draftStoreB.hasStoredDraft(sessionSlotA, "default"))

                val directoryB = withTimeout(90_000L) { apiB.nativeGateway.profileDirectory() }
                assertTrue(directoryB.profiles.contains("default"))
                val listedB =
                    withTimeout(60_000L) {
                        apiB.loadHistoryDirectory("default", DirectoryArchivedMode.INCLUDE)
                    }
                assertNull("Session directory load failed for another device identity B", listedB.error())
                val sessionsB = listedB.page.getOrThrow()
                assertFalse(
                    "Another device identity B must never list device identity A's session $sessionIdA",
                    sessionsB.any { row ->
                        expectedSessionKeyA in row.allKnownKeys() || row.storedSessionId.rawSessionId() == sessionIdA
                    },
                )
                val getSessionB = withTimeout(60_000L) { apiB.getSession(sessionIdA, "default") }
                assertTrue(
                    "Another device identity B must not read device identity A's session (got $getSessionB)",
                    getSessionB.isSuccess && getSessionB.getOrNull() == null,
                )

                hostB.stopActive(context)
                hostB.awaitPendingStops()
                access?.release()
                access = null
            } finally {
                releaseInflightLatch.countDown()
                inflightJob?.cancel()
                hostBRef?.stopActive(context)
                hostBRef?.awaitPendingStops()
                hostA.stopActive(context)
                hostA.awaitPendingStops()
                access?.release()
                sessionSlotARef?.let { slot ->
                    scopeARef?.let { scope -> ComposerDraftStore(context, scope).save(slot, ComposerQueue(), "") }
                }
                rawClientRef.get()?.close()
                rawRelayRef.get()?.close()
                if (sentinelExisted && sentinelBackup != null) {
                    sentinelFile.writeText(sentinelBackup)
                } else {
                    sentinelFile.delete()
                }
                if (!hermesHomeExisted && hermesHomeDir.list().isNullOrEmpty()) {
                    hermesHomeDir.delete()
                }
                prefs.edit(commit = true) { clear() }
                modelTransport.connectionPool.evictAll()
                modelTransport.dispatcher.executorService.shutdown()
            }
        }

    private fun runShellCommand(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            input.bufferedReader(Charsets.UTF_8).readText()
        }
    }

    private fun findRuntimePid(): Int? {
        val output = runShellCommand("pidof $runtimePackage").trim()
        return output
            .split(Regex("\\s+"))
            .firstNotNullOfOrNull { token -> token.toIntOrNull()?.takeIf { it > 0 } }
    }

    private fun makeGrant(
        grantId: String,
        deviceId: String,
        generation: Long,
        ops: Collection<RuntimeOperation> =
            listOf(
                RuntimeOperation.GATEWAY_STATS,
                RuntimeOperation.ISSUE_TICKET,
                RuntimeOperation.PING,
                RuntimeOperation.STOP,
            ),
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = grantId,
            userId = StandaloneRuntimeSessionHost.DEFAULT_USER_ID,
            deviceId = deviceId,
            botScope = StandaloneRuntimeSessionHost.DEFAULT_BOT_SCOPE,
            allowedOps = ops,
            expiresAtEpochMs = System.currentTimeMillis() + 300_000L,
            revocationGeneration = generation,
        )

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
        deviceId: String,
        grant: RuntimeIpcGrant,
    ): String {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(StandaloneRuntimeProtocol.DESCRIPTOR)
            data.writeString(grant.toJsonString())
            data.writeString(StandaloneRuntimeSessionHost.DEFAULT_USER_ID)
            data.writeString(deviceId)
            data.writeString(StandaloneRuntimeSessionHost.DEFAULT_BOT_SCOPE)
            assertTrue(binder.transact(code, data, reply, 0))
            reply.readException()
            requireNotNull(reply.readString())
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
