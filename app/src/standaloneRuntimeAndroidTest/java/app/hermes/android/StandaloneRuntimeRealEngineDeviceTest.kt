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
import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import app.hermes.android.runtime.contract.RuntimeGatewayStatsResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.contract.RuntimeStartProfile
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.Pipe
import okio.buffer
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
import java.io.File
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Dual-UID standalone runtime real-engine instrumentation tests (R2 Slice 3).
 *
 * Requires `:app` and `:runtime` APKs built with `-PenableStandaloneRuntime=true` ONLY (no
 * synthetic fixture flag), signed with the same key. Proves real PRoot unpack + manifest verify
 * inside `:runtime`'s distinct UID, zero API keys crossing into `:runtime`, full Hermes `v1.1.2`
 * turn round-trip via `:app`'s `ModelRelay` + `:runtime`'s `LoopbackTicketGatekeeper`, targeted
 * grant revocation while the same Hermes/PRoot PID stays alive, and bounded `TX_STOP` shutdown with
 * zero post-stop bytes and zero orphan lock holders.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@RunWith(AndroidJUnit4::class)
class StandaloneRuntimeRealEngineDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val runtimePackage =
        if (BuildConfig.DEBUG) {
            StandaloneRuntimeProtocol.DEBUG_RUNTIME_PACKAGE
        } else {
            StandaloneRuntimeProtocol.RUNTIME_PACKAGE
        }

    private val userId = "user-r2s3"
    private val deviceId = "device-r2s3"
    private val botScope = "bot-r2s3"
    private val appOnlySyntheticKey = "sk-app-only-synthetic-key-do-not-leak"

    private fun makeGrant(
        grantId: String,
        generation: Long,
        ops: Collection<RuntimeOperation> =
            listOf(
                RuntimeOperation.GATEWAY_STATS,
                RuntimeOperation.ISSUE_TICKET,
                RuntimeOperation.PING,
                RuntimeOperation.REVOKE_GRANT,
                RuntimeOperation.START_GATEWAY,
                RuntimeOperation.STOP,
            ),
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = grantId,
            userId = userId,
            deviceId = deviceId,
            botScope = botScope,
            allowedOps = ops,
            expiresAtEpochMs = System.currentTimeMillis() + 300_000L,
            revocationGeneration = generation,
        )

    private fun readLiveMinGeneration(client: StandaloneRuntimeClient): Long {
        var probeGen = lastObservedMinGen
        var attempt = 0
        while (probeGen <= MAX_LIVE_GEN_PROBE) {
            val probe =
                makeGrant(
                    grantId = "grant-gen-probe-$attempt",
                    generation = probeGen,
                    ops = listOf(RuntimeOperation.PING),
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

    private fun buildStartConfig(
        provider: Provider,
        relay: ModelRelay,
    ): RuntimeStartConfig {
        val config =
            RuntimeStartConfig(
                port = relay.port,
                grant = relay.grant,
                exportOwner = phoneTextDigest("r2s3-owner"),
                profiles =
                    listOf(
                        RuntimeStartProfile(
                            id = provider.id,
                            label = provider.label,
                            host = "127.0.0.1",
                            port = relay.port,
                            grant = relay.grant,
                            model = provider.model,
                            apiMode = provider.apiMode,
                        ),
                    ),
                zone = "UTC",
                login = null,
                model = provider.model,
                apiMode = provider.apiMode,
                applyModel = true,
                hosts = emptyList(),
            )
        assertFalse(
            "App-only bearer key must never enter RuntimeStartConfig",
            config.toJsonString().contains(appOnlySyntheticKey),
        )
        return config
    }

    private fun mockModelTransport(
        sawTurnPrompt: AtomicBoolean,
        sawAppOnlyBearer: AtomicBoolean,
        holdAStarted: CountDownLatch,
        relaySawAbortA: CountDownLatch,
        holdStopStarted: CountDownLatch,
        relaySawAbortStop: CountDownLatch,
    ): OkHttpClient {
        val callTags = ConcurrentHashMap<Call, String>()
        return OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .eventListenerFactory {
                object : EventListener() {
                    override fun canceled(call: Call) {
                        when (callTags.remove(call)) {
                            HOLD_TAG_A -> relaySawAbortA.countDown()
                            HOLD_TAG_STOP -> relaySawAbortStop.countDown()
                        }
                    }
                }
            }.addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "model.invalid")
                if (request.header("Authorization") == "Bearer $appOnlySyntheticKey") {
                    sawAppOnlyBearer.set(true)
                }
                val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                val stream = body.isNotEmpty() && JSONObject(body).optBoolean("stream")
                if (body.contains("real-engine-turn-check")) {
                    sawTurnPrompt.set(true)
                }
                val isHoldA = body.contains("REAL_ENGINE_STREAM_HOLD_A")
                val isHoldStop = body.contains("REAL_ENGINE_STREAM_HOLD_STOP")
                val isPostRevokeB = body.contains("REAL_ENGINE_POST_REVOKE_B")
                val type = if (stream) "text/event-stream" else "application/json"
                if ((isHoldA || isHoldStop) && stream) {
                    val holdTag = if (isHoldA) HOLD_TAG_A else HOLD_TAG_STOP
                    val startMarker = if (isHoldA) "hold-start-a:" else "hold-start-stop:"
                    val chunkPrefix = if (isHoldA) "hold-a" else "hold-stop"
                    callTags[chain.call()] = holdTag
                    if (isHoldA) holdAStarted.countDown() else holdStopStarted.countDown()
                    val pipe = Pipe(64 * 1024L)
                    Thread {
                        try {
                            val sink = pipe.sink.buffer()
                            val first =
                                """{"id":"chatcmpl-$chunkPrefix","object":"chat.completion.chunk","created":1,""" +
                                    """"model":"sample","choices":[{"index":0,""" +
                                    """"delta":{"role":"assistant","content":"$startMarker"},""" +
                                    """"finish_reason":null}]}"""
                            sink.writeUtf8("data: $first\n\n")
                            sink.flush()
                            var idx = 1
                            while (!chain.call().isCanceled() && idx <= 120) {
                                Thread.sleep(250L)
                                if (chain.call().isCanceled()) break
                                val chunk =
                                    """{"id":"chatcmpl-$chunkPrefix","object":"chat.completion.chunk","created":1,""" +
                                        """"model":"sample","choices":[{"index":0,""" +
                                        """"delta":{"content":"$chunkPrefix-$idx:"},""" +
                                        """"finish_reason":null}]}"""
                                sink.writeUtf8("data: $chunk\n\n")
                                sink.flush()
                                idx++
                            }
                            sink.close()
                        } catch (_: Exception) {
                            runCatching { pipe.sink.close() }
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                    val streamBody =
                        object : ResponseBody() {
                            override fun contentType() = type.toMediaType()

                            override fun contentLength() = -1L

                            override fun source() = pipe.source.buffer()
                        }
                    return@addInterceptor Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", type)
                        .body(streamBody)
                        .build()
                }
                val replyText = if (isPostRevokeB) "post-revoke-b-ok" else "real-engine-hermes-ok"
                val chunkContent =
                    """{"id":"chatcmpl-real","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,""" +
                        """"delta":{"role":"assistant","content":"$replyText"},""" +
                        """"finish_reason":null}]}"""
                val chunkStop =
                    """{"id":"chatcmpl-real","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
                val okJson =
                    """{"id":"chatcmpl-real","object":"chat.completion","created":1,"model":"sample",""" +
                        """"choices":[{"index":0,"message":{"role":"assistant","content":"$replyText"},""" +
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
    }

    @Test
    fun test01_realHermesFullTurnTargetedRevokeAndStopCancel() =
        runBlocking {
            val sawTurnPrompt = AtomicBoolean(false)
            val sawAppOnlyBearer = AtomicBoolean(false)
            val holdAStarted = CountDownLatch(1)
            val relaySawAbortA = CountDownLatch(1)
            val holdStopStarted = CountDownLatch(1)
            val relaySawAbortStop = CountDownLatch(1)
            val modelTransport =
                mockModelTransport(
                    sawTurnPrompt = sawTurnPrompt,
                    sawAppOnlyBearer = sawAppOnlyBearer,
                    holdAStarted = holdAStarted,
                    relaySawAbortA = relaySawAbortA,
                    holdStopStarted = holdStopStarted,
                    relaySawAbortStop = relaySawAbortStop,
                )
            val provider =
                Provider(
                    url = "https://model.invalid/v1".toHttpUrl(),
                    model = "sample",
                    key = appOnlySyntheticKey,
                    label = "Sample",
                )
            val relay = ModelRelay(provider, modelTransport)
            val wsClient =
                OkHttpClient
                    .Builder()
                    .proxy(Proxy.NO_PROXY)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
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
            var accessTurnA: PhoneAccess? = null
            var accessTurnB: PhoneAccess? = null
            var accessRevokedA: PhoneAccess? = null
            var accessValidB: PhoneAccess? = null
            var wrongModeAccess: PhoneAccess? = null
            var wsA: WebSocket? = null
            var wsB: WebSocket? = null
            var httpTicketWs: WebSocket? = null
            val preStopGrant: RuntimeIpcGrant
            val postStopGeneration: Long
            try {
                assertTrue(probeBound)
                assertTrue(probeConnected.await(5_000L, TimeUnit.MILLISECONDS))
                val probeBinder = requireNotNull(probeBinderRef.get())

                val client = connectClient()
                try {
                    val liveGen = readLiveMinGeneration(client)
                    val adminGrant = makeGrant("grant-r2s3-admin", liveGen + 1L)
                    val grantA = makeGrant("grant-r2s3-a", liveGen)
                    val grantB = makeGrant("grant-r2s3-b", liveGen + 1L)
                    preStopGrant = adminGrant
                    val startConfig = buildStartConfig(provider, relay)

                    val start =
                        withTimeout(300_000L) {
                            withContext(Dispatchers.IO) {
                                client.startGateway(adminGrant, userId, deviceId, botScope, startConfig)
                            }
                        }
                    val runtimeAppInfo =
                        context.packageManager
                            .getApplicationInfo(runtimePackage, PackageManager.ApplicationInfoFlags.of(0L))
                    val runtimeUid = runtimeAppInfo.uid
                    assertNotEquals("serviceUid must differ from caller UID", Process.myUid(), start.serviceUid)
                    assertEquals(runtimeUid, start.serviceUid)
                    assertTrue(start.gatewayRunning)
                    assertTrue(PhoneProtocol.instance.matches(start.home))
                    val runtimeTempDir = File(requireNotNull(runtimeAppInfo.dataDir), "cache/gt")
                    val sampleSocket = File(runtimeTempDir, "pymp-12345678/listener-12345678")
                    val sampleSocketBytes = sampleSocket.absolutePath.toByteArray(Charsets.UTF_8).size
                    assertTrue(
                        "Expected sun_path < $UNIX_SUN_PATH_LIMIT_BYTES bytes for ${sampleSocket.absolutePath} " +
                            "(was $sampleSocketBytes)",
                        sampleSocketBytes < UNIX_SUN_PATH_LIMIT_BYTES,
                    )

                    // 1. Full real upstream Hermes v1.1.2 turn via PhoneAccess + Api + NativeGateway.
                    val binding =
                        StandalonePhoneBinding(
                            bridge = client,
                            grantProvider = { adminGrant },
                            expectedUserId = userId,
                            expectedDeviceId = deviceId,
                            expectedBotScope = botScope,
                            startConfig = startConfig,
                        )
                    val onLostFired = AtomicBoolean(false)
                    binding.onLost = { onLostFired.set(true) }
                    access = PhoneAccess(start.home, start.port, binding)
                    val api = Api(context, access)

                    val directory = withTimeout(90_000L) { api.nativeGateway.profileDirectory() }
                    assertTrue(directory.profiles.contains("default"))
                    val connection = withTimeout(60_000L) { api.nativeGateway.open() }
                    try {
                        val key = Api.newIdempotencyKey()
                        val attached = withTimeout(60_000L) { attachNative(connection, null, key) }
                        assertEquals(NativeChatContract.SessionAuthority, attached.contract)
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
                                    "real-engine-turn-check",
                                    key,
                                    false,
                                    checkpoint,
                                    save = { true },
                                )
                            }
                        assertEquals("completed", completion.status)
                        assertTrue("ModelRelay did not receive prompt from real Hermes", sawTurnPrompt.get())
                        assertTrue("ModelRelay did not attach app-only bearer key", sawAppOnlyBearer.get())
                        assertEquals("real-engine-hermes-ok", turn.streamedText.trim())

                        val history =
                            withTimeout(60_000L) {
                                api.getSessionMessagesOutcome(attached.storedSessionId, "default")
                            }
                        assertTrue(history is SessionMessagesOutcome.Success)
                        val messages = (history as SessionMessagesOutcome.Success).messages
                        assertTrue(
                            messages.any {
                                it.role == "user" && it.content.contains("real-engine-turn-check")
                            },
                        )
                        assertTrue(
                            messages.any {
                                it.role == "assistant" && it.content.contains("real-engine-hermes-ok")
                            },
                        )
                    } finally {
                        connection.close()
                    }

                    // 2. Targeted TX_REVOKE_GRANT against the exact same live Hermes/PRoot port.
                    val ticketA = client.issueTicket(grantA, userId, deviceId, botScope, socket = false)
                    val ticketB = client.issueTicket(grantB, userId, deviceId, botScope, socket = false)
                    val wsTicketA = client.issueTicket(grantA, userId, deviceId, botScope, socket = true)
                    val wsTicketB = client.issueTicket(grantB, userId, deviceId, botScope, socket = true)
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
                                    if (text.contains("gateway.ready")) wsAReady.countDown()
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
                                        frame.optJSONObject("result") != null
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
                    assertTrue(wsAReady.await(15_000L, TimeUnit.MILLISECONDS))
                    assertTrue(wsBReady.await(15_000L, TimeUnit.MILLISECONDS))

                    // Start an active Hermes turn over grantA; its HTTP/WS tickets are consumed on connect.
                    accessTurnA = PhoneAccess(start.home, start.port, grantScopedBinding(client, grantA))
                    val apiTurnA = Api(context, requireNotNull(accessTurnA))
                    val connA = withTimeout(60_000L) { apiTurnA.nativeGateway.open() }
                    val turnA = LiveTurn()
                    val turnADeferred =
                        async {
                            try {
                                val keyA = Api.newIdempotencyKey()
                                val attachedA = attachNative(connA, null, keyA)
                                val checkpointA =
                                    NativeCheckpoint(
                                        attachedA.snapshot.getString("replay_epoch"),
                                        attachedA.snapshot.getLong("last_sequence"),
                                    )
                                val streamA = NativeTurnStream(checkpointA)
                                turnA.native = streamA
                                Result.success(
                                    streamA.read(
                                        connA,
                                        attachedA,
                                        turnA,
                                        "REAL_ENGINE_STREAM_HOLD_A verify targeted revoke",
                                        keyA,
                                        false,
                                        checkpointA,
                                        save = { true },
                                    ),
                                )
                            } catch (failure: Exception) {
                                Result.failure(failure)
                            } finally {
                                connA.close()
                            }
                        }
                    withTimeout(60_000L) {
                        while (!turnA.streamedText.contains("hold-start-a:")) {
                            delay(50L)
                        }
                    }
                    assertTrue("Grant A hold stream must be active in ModelRelay", holdAStarted.await(1, TimeUnit.SECONDS))

                    val revoke =
                        client.revokeGrant(
                            grant = adminGrant,
                            expectedUserId = userId,
                            expectedDeviceId = deviceId,
                            expectedBotScope = botScope,
                            targetGrantId = grantA.grantId,
                            bumpGeneration = false,
                        )
                    // wsTicketA and accessTurnA's connect tickets were consumed; only unconsumed ticketA remains queued.
                    assertEquals(1, revoke.droppedTickets)
                    assertTrue(wsAClosed.await(5_000L, TimeUnit.MILLISECONDS))
                    val turnAOutcome = withTimeout(15_000L) { turnADeferred.await() }
                    assertTrue("Grant A held turn must abort on revokeGrant(grantA)", turnAOutcome.isFailure)
                    val frozenTextA = turnA.streamedText
                    delay(500L)
                    assertEquals("Zero post-revoke bytes allowed for grantA", frozenTextA, turnA.streamedText)
                    assertTrue(
                        "ModelRelay must observe upstream abort/close after grantA revoke",
                        relaySawAbortA.await(15_000L, TimeUnit.MILLISECONDS),
                    )
                    assertTrue(wsB.send("""{"jsonrpc":"2.0","id":"ping-b","method":"ping","params":{}}"""))
                    assertTrue(wsBPingOk.await(10_000L, TimeUnit.MILLISECONDS))
                    assertFalse(wsBFailed.get())

                    accessRevokedA = PhoneAccess(start.home, start.port, staticTicketBinding(ticketA.ticketId))
                    val profilesReq =
                        Request.Builder().url(requireNotNull(phoneOrigin.resolve("/api/profiles"))).build()
                    try {
                        accessRevokedA.client.newCall(profilesReq).execute().close()
                        fail("Revoked HTTP ticket A must be rejected with 401")
                    } catch (_: GatewayGrantExpired) {
                        // Expected 401 mapping.
                    }
                    assertSecurityDenied("grant_revoked") {
                        client.issueTicket(grantA, userId, deviceId, botScope, socket = false)
                    }

                    // Wrong-mode tickets are also rejected with HTTP 401.
                    val wrongWsTicket = client.issueTicket(grantB, userId, deviceId, botScope, socket = true)
                    wrongModeAccess = PhoneAccess(start.home, start.port, staticTicketBinding(wrongWsTicket.ticketId))
                    try {
                        wrongModeAccess.client.newCall(profilesReq).execute().close()
                        fail("WS ticket on HTTP must return 401")
                    } catch (_: GatewayGrantExpired) {
                        // Expected 401 mapping.
                    }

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
                    assertTrue(httpWsDone.await(10_000L, TimeUnit.MILLISECONDS))
                    assertFalse(httpWsOpened.get())
                    assertEquals(401, httpWsCode.get())

                    accessValidB = PhoneAccess(start.home, start.port, staticTicketBinding(ticketB.ticketId))
                    accessValidB.client.newCall(profilesReq).execute().use { resp ->
                        assertEquals(200, resp.code)
                        assertTrue(resp.body.string().contains("default"))
                    }

                    // Complete a real Hermes turn on grantB while the same Hermes/PRoot PID stays alive.
                    accessTurnB = PhoneAccess(start.home, start.port, grantScopedBinding(client, grantB))
                    val apiTurnB = Api(context, requireNotNull(accessTurnB))
                    val postRevokeConnB = withTimeout(60_000L) { apiTurnB.nativeGateway.open() }
                    try {
                        val keyB = Api.newIdempotencyKey()
                        val attachedB = withTimeout(60_000L) { attachNative(postRevokeConnB, null, keyB) }
                        val checkpointB =
                            NativeCheckpoint(
                                attachedB.snapshot.getString("replay_epoch"),
                                attachedB.snapshot.getLong("last_sequence"),
                            )
                        val streamB = NativeTurnStream(checkpointB)
                        val turnB = LiveTurn().apply { native = streamB }
                        val completionB =
                            withTimeout(180_000L) {
                                streamB.read(
                                    postRevokeConnB,
                                    attachedB,
                                    turnB,
                                    "REAL_ENGINE_POST_REVOKE_B verify grantB",
                                    keyB,
                                    false,
                                    checkpointB,
                                    save = { true },
                                )
                            }
                        assertEquals("completed", completionB.status)
                        assertEquals("post-revoke-b-ok", turnB.streamedText.trim())
                    } finally {
                        postRevokeConnB.close()
                    }

                    val liveStats = client.gatewayStats(adminGrant, userId, deviceId, botScope)
                    assertTrue(liveStats.gatewayRunning)
                    assertEquals(0, liveStats.activeTurnCount)
                    assertEquals(0, liveStats.cancelledTurnCount)
                    assertEquals(0, liveStats.completedTurnCount)
                    assertTrue(liveStats.revokedTicketRejects >= 3)

                    // 3. Slow streamed turn held open on grantB in ModelRelay + TX_STOP cancellation.
                    val slowConn = withTimeout(60_000L) { apiTurnB.nativeGateway.open() }
                    val slowTurn = LiveTurn()
                    val slowDeferred =
                        async {
                            try {
                                val key = Api.newIdempotencyKey()
                                val attached = attachNative(slowConn, null, key)
                                val checkpoint =
                                    NativeCheckpoint(
                                        attached.snapshot.getString("replay_epoch"),
                                        attached.snapshot.getLong("last_sequence"),
                                    )
                                val stream = NativeTurnStream(checkpoint)
                                slowTurn.native = stream
                                Result.success(
                                    stream.read(
                                        slowConn,
                                        attached,
                                        slowTurn,
                                        "REAL_ENGINE_STREAM_HOLD_STOP verify stop",
                                        key,
                                        false,
                                        checkpoint,
                                        save = { true },
                                    ),
                                )
                            } catch (failure: Exception) {
                                Result.failure(failure)
                            } finally {
                                slowConn.close()
                            }
                        }

                    withTimeout(60_000L) {
                        while (!slowTurn.streamedText.contains("hold-start-stop:")) {
                            delay(50L)
                        }
                    }
                    assertTrue("Hold stream must be active in ModelRelay", holdStopStarted.await(1, TimeUnit.SECONDS))

                    val stop = client.stop(adminGrant, userId, deviceId, botScope)
                    assertTrue(stop.stopped)
                    assertTrue(stop.minGeneration > adminGrant.revocationGeneration)
                    postStopGeneration = stop.minGeneration
                    assertEquals(RuntimeConnectionState.STOPPED, client.state())
                    assertFalse(binding.alive)
                    assertTrue(onLostFired.get())

                    val turnOutcome = withTimeout(15_000L) { slowDeferred.await() }
                    assertTrue("Held turn must abort on TX_STOP", turnOutcome.isFailure)
                    val frozenText = slowTurn.streamedText
                    delay(500L)
                    assertEquals("Zero post-stop bytes allowed", frozenText, slowTurn.streamedText)
                    assertTrue(
                        "ModelRelay must observe upstream abort/close after TX_STOP",
                        relaySawAbortStop.await(15_000L, TimeUnit.MILLISECONDS),
                    )

                    assertSecurityDenied("generation_revoked") {
                        rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_ISSUE_TICKET, preStopGrant)
                    }
                    val postStopGrant = makeGrant("grant-r2s3-post-stop", postStopGeneration)
                    val postStats =
                        RuntimeGatewayStatsResponse.fromJsonString(
                            rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_GATEWAY_STATS, postStopGrant),
                        )
                    assertFalse(postStats.gatewayRunning)
                    assertTrue(postStats.stopped)
                    assertEquals(postStopGeneration, postStats.minGeneration)
                    assertEquals(0, postStats.activeTurnCount)
                } finally {
                    wsA?.cancel()
                    wsB?.cancel()
                    httpTicketWs?.cancel()
                    wsClient.dispatcher.cancelAll()
                    wsClient.connectionPool.evictAll()
                    wsClient.dispatcher.executorService.shutdown()
                    accessTurnA?.release()
                    accessTurnB?.release()
                    accessRevokedA?.release()
                    accessValidB?.release()
                    wrongModeAccess?.release()
                    access?.release()
                    client.close()
                }
            } finally {
                relay.close()
                modelTransport.connectionPool.evictAll()
                modelTransport.dispatcher.executorService.shutdown()
                if (probeBound) {
                    try {
                        context.unbindService(probeConnection)
                    } catch (_: IllegalArgumentException) {
                        // Already unbound.
                    }
                }
            }

            // Fresh rebind permanently rejects pre-stop grant.
            val rebound = connectClient()
            try {
                assertSecurityDenied("generation_revoked") {
                    rebound.issueTicket(preStopGrant, userId, deviceId, botScope, socket = false)
                }
                val freshGrant = makeGrant("grant-r2s3-after-stop", postStopGeneration)
                val ping = rebound.ping(freshGrant, userId, deviceId, botScope)
                assertFalse(ping.stopped)
                assertEquals(postStopGeneration, ping.minGeneration)
            } finally {
                rebound.close()
            }
        }

    @Test
    fun test02_rebindAfterStopHasNoOrphanLockAndRestartsCleanly() =
        runBlocking {
            val provider =
                Provider(
                    url = "https://model.invalid/v1".toHttpUrl(),
                    model = "sample",
                    key = appOnlySyntheticKey,
                    label = "Sample",
                )
            val modelTransport =
                mockModelTransport(
                    sawTurnPrompt = AtomicBoolean(false),
                    sawAppOnlyBearer = AtomicBoolean(false),
                    holdAStarted = CountDownLatch(1),
                    relaySawAbortA = CountDownLatch(1),
                    holdStopStarted = CountDownLatch(1),
                    relaySawAbortStop = CountDownLatch(1),
                )
            val relay = ModelRelay(provider, modelTransport)
            val client = connectClient()
            var access: PhoneAccess? = null
            try {
                val liveGen = readLiveMinGeneration(client)
                val grant = makeGrant("grant-r2s3-restart", liveGen)
                val startConfig = buildStartConfig(provider, relay)
                val start =
                    withTimeout(300_000L) {
                        withContext(Dispatchers.IO) {
                            client.startGateway(grant, userId, deviceId, botScope, startConfig)
                        }
                    }
                assertTrue(start.gatewayRunning)
                val binding =
                    StandalonePhoneBinding(
                        bridge = client,
                        grantProvider = { grant },
                        expectedUserId = userId,
                        expectedDeviceId = deviceId,
                        expectedBotScope = botScope,
                        startConfig = startConfig,
                    )
                access = PhoneAccess(start.home, start.port, binding)
                val profilesReq = Request.Builder().url(requireNotNull(phoneOrigin.resolve("/api/profiles"))).build()
                access.client.newCall(profilesReq).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertTrue(resp.body.string().contains("default"))
                }
                assertTrue(client.stop(grant, userId, deviceId, botScope).stopped)
            } finally {
                access?.release()
                client.close()
                relay.close()
                modelTransport.connectionPool.evictAll()
                modelTransport.dispatcher.executorService.shutdown()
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

    private fun grantScopedBinding(
        client: StandaloneRuntimeClient,
        grant: RuntimeIpcGrant,
    ): PhoneGatewayBinding =
        object : PhoneGatewayBinding {
            @Volatile override var onLost: (() -> Unit)? = null
            override val alive: Boolean
                get() = client.state() == RuntimeConnectionState.CONNECTED

            override fun grant(socket: Boolean): String =
                client
                    .issueTicket(
                        grant = grant,
                        expectedUserId = userId,
                        expectedDeviceId = deviceId,
                        expectedBotScope = botScope,
                        socket = socket,
                    ).ticketId

            override fun sampleRelay(
                generation: String,
                subject: String,
                after: Long?,
            ): JSONObject = JSONObject().put("generation", generation).put("subject", subject)

            override suspend fun cancelStartup() = Unit

            override fun close() = Unit
        }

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
        const val UNIX_SUN_PATH_LIMIT_BYTES = 108
        const val HOLD_TAG_A = "hold-a"
        const val HOLD_TAG_STOP = "hold-stop"

        @Volatile private var lastObservedMinGen = 0L
    }
}
