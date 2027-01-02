package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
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
    ): OkHttpClient =
        OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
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
                if (body.contains("prod-entry-turn-check")) {
                    sawTurnPrompt.set(true)
                }
                val type = if (stream) "text/event-stream" else "application/json"
                val chunkContent =
                    """{"id":"chatcmpl-prod","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,""" +
                        """"delta":{"role":"assistant","content":"prod-entry-ok"},""" +
                        """"finish_reason":null}]}"""
                val chunkStop =
                    """{"id":"chatcmpl-prod","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
                val okJson =
                    """{"id":"chatcmpl-prod","object":"chat.completion","created":1,"model":"sample",""" +
                        """"choices":[{"index":0,"message":{"role":"assistant","content":"prod-entry-ok"},""" +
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
            val draftKey = "r2s4_draft_persistence_marker"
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
                scopeA.chatPreferences(context).edit(commit = true) { putString(draftKey, draftValue) }
                val homeA1 = start.home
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
                } finally {
                    connection.close()
                }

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

                // Restart for same authorized identity A: home id and draft scope must match homeA1.
                val restartedA =
                    withTimeout(320_000L) {
                        host.startAndOpenAccess(context) {}
                    }
                access = restartedA
                val homeA2 = requireNotNull(clientRef.get()?.lastStart?.get()).home
                assertEquals("Restarting same authorized identity must preserve gatewayHome", homeA1, homeA2)
                val apiA2 = Api(context, restartedA)
                val scopeA2 = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(apiA2.identity))
                assertEquals(scopeA.key, scopeA2.key)
                assertEquals(draftValue, scopeA2.chatPreferences(context).getString(draftKey, null))

                host.stopActive(context)
                host.awaitPendingStops()
                access = null

                // Distinct identity (different deviceId) must get a distinct home id and isolated draft scope.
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
                assertNotEquals("Distinct identity must receive a distinct gatewayHome", homeA1, homeB)
                val scopeB = AccountStorageScope.forAccount(phoneOrigin, requireNotNull(Api(context, openedB).identity))
                assertNotEquals(scopeA.key, scopeB.key)
                assertEquals(null, scopeB.chatPreferences(context).getString(draftKey, null))
                hostB.stopActive(context)
                hostB.awaitPendingStops()
                access = null
            } finally {
                hostBRef?.stopActive(context)
                hostBRef?.awaitPendingStops()
                host.stopActive(context)
                host.awaitPendingStops()
                access?.release()
                scopeARef?.chatPreferences(context)?.edit(commit = true) { remove(draftKey) }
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
