package app.hermes.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 14+ (API 34+) instrumented tests covering **in-process binding reload** and **simulated
 * API 35+ `dataSync` quota exhaustion** wake recovery against strictly isolated loopback sockets
 * (no external network):
 * - Loopback `ServerSocket` HTTP/1.1 test double emulating `relay/server.py` wake queueing & 300s
 *   TTL (`POST /devices/{id}/wake` -> `{"hermes_wake":"1","device_id":...}`).
 * - Loopback HTTPS `MockWebServer` emulating `hermes-mobile-app-connector` v2 endpoints for
 *   `POST /devices/{id}/pending`, `POST /devices/{id}/results/{reqId}`, and `GET /requests/{reqId}`.
 * - Real persisted `SharedPreferences` (`ConnectorFgsQuotaStore`, `ConnectorBindingMetadataStore`,
 *   `MobileGrantStore`, `MobileRegistration`, `MobileReceiptLog`) and AndroidKeyStore binding.
 *
 * Boundary — these tests do **not** verify:
 * - OS process kill / reclamation (e.g. `am force-stop` or LMK); reload is simulated in-process by
 *   clearing `MobileConnectorBackgroundRegistry` in-memory references while keeping disk state.
 * - Real `WorkManager` scheduling or `MobileConnectorWakeWorker` execution (`RecordingWorkScheduler`
 *   only captures the enqueued `OneTimeWorkRequest` spec and input data).
 * - Real FCM push delivery or OS-enforced Android 15+ `dataSync` foreground-service timeout
 *   callbacks (API 35+ behavior is simulated via `sdkIntProvider = { 35 }`).
 */
@RunWith(AndroidJUnit4::class)
class ConnectorWakeProcessReclaimDeviceTest {
    private val wakeTtlMs = 300_000L

    private class FakePhoneLock(
        initialUnlocked: Boolean,
    ) : PhoneLock {
        @Volatile
        var isUnlocked: Boolean = initialUnlocked

        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable = AutoCloseable {}
    }

    private class RecordingWorkScheduler : RelayWorkScheduler {
        val periodicCalls = mutableListOf<Triple<String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest>>()
        val oneTimeCalls = mutableListOf<Triple<String, ExistingWorkPolicy, OneTimeWorkRequest>>()
        val cancelled = mutableListOf<String>()

        override fun enqueueUniquePeriodic(
            uniqueWorkName: String,
            policy: ExistingPeriodicWorkPolicy,
            request: PeriodicWorkRequest,
        ) {
            periodicCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun enqueueUniqueOneTime(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            oneTimeCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun cancelUniqueWork(uniqueWorkName: String) {
            cancelled += uniqueWorkName
        }
    }

    private data class QueuedWake(
        val deviceId: String,
        val profile: String,
        val expiresAtMs: Long,
    )

    /**
     * Minimal isolated loopback `ServerSocket` HTTP/1.1 test double matching `relay/server.py`
     * silent wake semantics (`POST /devices/{id}/wake` + 300s `device_wakes` TTL).
     */
    private class LoopbackRelayWakeServer(
        private val clockWallMs: () -> Long,
        private val wakeTtlMs: Long = 300_000L,
    ) : AutoCloseable {
        private val running = AtomicBoolean(true)
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()
        private val queue = ConcurrentLinkedQueue<QueuedWake>()
        val wakeRequestsReceived = AtomicInteger(0)
        val port: Int get() = serverSocket.localPort

        init {
            executor.execute {
                while (running.get()) {
                    val client =
                        try {
                            serverSocket.accept()
                        } catch (_: Exception) {
                            break
                        }
                    executor.execute { handleClient(client) }
                }
            }
        }

        private fun handleClient(socket: Socket) {
            socket.use { client ->
                client.soTimeout = 5_000
                val input = BufferedInputStream(client.getInputStream())
                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore('?')
                var contentLength = 0
                while (true) {
                    val header = readAsciiLine(input) ?: return
                    if (header.isEmpty()) break
                    if (header.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val bodyBytes =
                    if (contentLength > 0) {
                        readExactBytes(input, contentLength.coerceAtMost(16_384))
                    } else {
                        ByteArray(0)
                    }
                val bodyText = String(bodyBytes, StandardCharsets.UTF_8)
                val response = route(method, path, bodyText)
                val payload = response.second.toByteArray(StandardCharsets.UTF_8)
                val statusText =
                    when (response.first) {
                        200 -> "OK"
                        204 -> "No Content"
                        400 -> "Bad Request"
                        else -> "Not Found"
                    }
                val headerText =
                    buildString {
                        append("HTTP/1.1 ${response.first} $statusText\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Content-Length: ${payload.size}\r\n")
                        append("Connection: close\r\n")
                        append("\r\n")
                    }
                val out = client.getOutputStream()
                out.write(headerText.toByteArray(StandardCharsets.US_ASCII))
                out.write(payload)
                out.flush()
            }
        }

        private fun route(
            method: String,
            path: String,
            bodyText: String,
        ): Pair<Int, String> {
            val wakeMatch = Regex("^/devices/([A-Za-z0-9_-]{1,128})/wake$").matchEntire(path)
            if (method == "POST" && wakeMatch != null) {
                val deviceId = wakeMatch.groupValues[1]
                val json = if (bodyText.isBlank()) JSONObject() else JSONObject(bodyText)
                val profile = json.optString("profile", "default").ifBlank { "default" }
                val createdAtMs = json.optLong("created_at_ms", clockWallMs())
                wakeRequestsReceived.incrementAndGet()
                queue.add(
                    QueuedWake(
                        deviceId = deviceId,
                        profile = profile,
                        expiresAtMs = createdAtMs + wakeTtlMs,
                    ),
                )
                return 200 to JSONObject().put("queued", true).toString()
            }
            if (method == "GET" && path == "/v1/next-wake") {
                val now = clockWallMs()
                while (true) {
                    val next = queue.poll() ?: return 204 to ""
                    if (now < next.expiresAtMs) {
                        return 200 to
                            JSONObject()
                                .put(EXTRA_CONNECTOR_WAKE_FLAG, "1")
                                .put(EXTRA_CONNECTOR_WAKE_DEVICE_ID, next.deviceId)
                                .put(EXTRA_CONNECTOR_WAKE_PROFILE, next.profile)
                                .toString()
                    }
                }
            }
            return 404 to JSONObject().put("error", "missing").toString()
        }

        fun postWake(
            deviceId: String,
            profile: String,
            createdAtMs: Long = clockWallMs(),
        ): Int {
            val body =
                JSONObject()
                    .put("profile", profile)
                    .put("created_at_ms", createdAtMs)
                    .toString()
            return sendLoopbackHttp("POST", "/devices/$deviceId/wake", body).first
        }

        fun fetchNextWakeData(): Map<String, String>? {
            val (code, body) = sendLoopbackHttp("GET", "/v1/next-wake", "")
            if (code != 200 || body.isBlank()) return null
            val json = JSONObject(body)
            return buildMap {
                json.keys().forEach { key -> put(key, json.getString(key)) }
            }
        }

        private fun sendLoopbackHttp(
            method: String,
            path: String,
            body: String,
        ): Pair<Int, String> {
            Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
                socket.soTimeout = 5_000
                val payload = body.toByteArray(StandardCharsets.UTF_8)
                val req =
                    buildString {
                        append("$method $path HTTP/1.1\r\n")
                        append("Host: 127.0.0.1:$port\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Content-Length: ${payload.size}\r\n")
                        append("Connection: close\r\n")
                        append("\r\n")
                    }
                val out = socket.getOutputStream()
                out.write(req.toByteArray(StandardCharsets.US_ASCII))
                out.write(payload)
                out.flush()
                val input = BufferedInputStream(socket.getInputStream())
                val statusLine = readAsciiLine(input) ?: return 0 to ""
                val code =
                    statusLine
                        .split(' ')
                        .getOrNull(1)
                        ?.toIntOrNull() ?: 0
                var contentLength = 0
                while (true) {
                    val header = readAsciiLine(input) ?: break
                    if (header.isEmpty()) break
                    if (header.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val bodyBytes =
                    if (contentLength > 0) {
                        readExactBytes(input, contentLength)
                    } else {
                        ByteArray(0)
                    }
                return code to String(bodyBytes, StandardCharsets.UTF_8)
            }
        }

        private fun readAsciiLine(input: BufferedInputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (out.size() == 0) null else out.toString(StandardCharsets.US_ASCII.name())
                if (b == '\n'.code) {
                    val raw = out.toByteArray()
                    val end = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                    return String(raw, 0, end, StandardCharsets.US_ASCII)
                }
                out.write(b)
            }
        }

        private fun readExactBytes(
            input: BufferedInputStream,
            count: Int,
        ): ByteArray {
            val buffer = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(buffer, offset, count - offset)
                if (read <= 0) break
                offset += read
            }
            return if (offset == count) buffer else buffer.copyOf(offset)
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    private class ConnectorFixture(
        val app: Context,
        val server: MockWebServer,
        val client: OkHttpClient,
        val api: Api,
        val origin: HttpUrl,
        val scope: AccountStorageScope,
        val account: DashboardAccount,
        val profile: String,
        val binding: MobileBinding,
        val subject: MobileGrantSubject,
        val pendingClaims: AtomicInteger,
        val resultSubmits: AtomicInteger,
        val submittedRecords: ConcurrentLinkedQueue<JSONObject>,
        private val pendingQueue: ConcurrentLinkedQueue<JSONObject>,
    ) : AutoCloseable {
        fun enqueueRequest(row: JSONObject) {
            pendingQueue.add(JSONObject(row.toString()))
        }

        fun clearPending() {
            pendingQueue.clear()
        }

        override fun close() {
            MobileConnectorBackgroundRegistry.clearBinding(
                subject = subject,
                context = app,
                clearPersisted = true,
            )
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            ConnectorFgsQuotaStore.forContext(app).clear()
            ConnectorBindingMetadataStore.forContext(app).clear(subject)
            runCatching { MobileGrantStore.forContext(app).revokeSubject(subject) }
            runCatching { SharedPreferencesMobileGrantStorage(app).remove(subject.storageKey()) }
            val remindersFile = File(app.noBackupFilesDir, "mobile-reminders-v2-${subject.storageKey()}.json")
            runCatching { remindersFile.delete() }
            api.deactivate()
            runCatching { server.shutdown() }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            val key = UUID.nameUUIDFromBytes(scope.identity.encodeToByteArray())
            for (feature in listOf("calendar_registration", "mobile_effects")) {
                app.deleteSharedPreferences(accountPreferenceName(feature, key))
            }
            val grantKey = UUID.nameUUIDFromBytes(subject.storageKey().encodeToByteArray())
            app.deleteSharedPreferences(accountPreferenceName("mobile_grant_policy_v2", grantKey))
        }
    }

    private fun newConnectorFixture(
        app: Context,
        profile: String = "wakebot",
    ): ConnectorFixture {
        val pendingClaims = AtomicInteger(0)
        val resultSubmits = AtomicInteger(0)
        val pendingQueue = ConcurrentLinkedQueue<JSONObject>()
        val offeredById = LinkedHashMap<String, JSONObject>()
        val submittedRecords = ConcurrentLinkedQueue<JSONObject>()
        val recordsById = LinkedHashMap<String, JSONObject>()
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        val server = MockWebServer()
        server.useHttps(serverKeys.sslSocketFactory(), false)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    return when {
                        request.method == "POST" && path.endsWith("/pending") -> {
                            pendingClaims.incrementAndGet()
                            val batch = JSONArray()
                            synchronized(offeredById) {
                                while (batch.length() < MOBILE_CONNECTOR_MAX_CLAIM_BATCH) {
                                    val row = pendingQueue.poll() ?: break
                                    offeredById[row.getString("id")] = JSONObject(row.toString())
                                    batch.put(row)
                                }
                            }
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody(JSONObject().put("requests", batch).toString())
                        }
                        request.method == "POST" && path.contains("/results/") -> {
                            resultSubmits.incrementAndGet()
                            val reqId = path.substringAfterLast("/results/")
                            val body = JSONObject(request.body.readUtf8())
                            val resultJson = body.getJSONObject("result")
                            val original =
                                synchronized(offeredById) { offeredById[reqId] }
                                    ?: return MockResponse().setResponseCode(404)
                            val record =
                                JSONObject()
                                    .put("id", original.getString("id"))
                                    .put("profile", original.getString("profile"))
                                    .put("device_id", original.getString("device_id"))
                                    .put("operation", original.getString("operation"))
                                    .put("arguments", original.getJSONObject("arguments"))
                                    .put("status", resultJson.getString("status"))
                                    .put("created_at", original.get("created_at"))
                                    .put("expires_at", original.get("expires_at"))
                                    .put("result", resultJson)
                            synchronized(recordsById) { recordsById[reqId] = record }
                            submittedRecords.add(JSONObject(record.toString()))
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody(record.toString())
                        }
                        request.method == "GET" && path.contains("/requests/") -> {
                            val reqId = path.substringAfterLast("/requests/")
                            val stored =
                                synchronized(recordsById) { recordsById[reqId] }
                                    ?: synchronized(offeredById) { offeredById[reqId] }
                                    ?: return MockResponse().setResponseCode(404)
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody(stored.toString())
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val origin = "https://127.0.0.1:${server.port}/".toHttpUrl()
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        val creds =
            object : NativeCredentialStore {
                private var value: NativeCredentials? =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1_000L + 3_600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read(): NativeCredentials? = value

                override fun write(credentials: NativeCredentials?) {
                    value = credentials
                }
            }
        val api = Api(origin, client, HermesNativeAuth(origin, client, creds))
        val scope = AccountStorageScope.forAccount(origin, identity)
        val account = DashboardAccount(api, scope, identity.userId)
        val binding = mobileBinding(scope, profile)
        val registration = MobileRegistration(app, scope, profile, false)
        registration.prepare(binding.id, withdrawing = false)
        registration.acknowledge(binding.id, withdrawn = false)
        val subject =
            MobileGrantSubject(
                serverOrigin = origin.toString().removeSuffix("/"),
                accountIdentity = scope.identity,
                deviceId = binding.id,
                botProfile = profile,
            )
        assertTrue(
            ConnectorBindingMetadataStore
                .forContext(app)
                .save(ConnectorPersistedBindingMeta.fromSubject(subject, binding.id)),
        )
        return ConnectorFixture(
            app = app,
            server = server,
            client = client,
            api = api,
            origin = origin,
            scope = scope,
            account = account,
            profile = profile,
            binding = binding,
            subject = subject,
            pendingClaims = pendingClaims,
            resultSubmits = resultSubmits,
            submittedRecords = submittedRecords,
            pendingQueue = pendingQueue,
        )
    }

    private fun connectorRequestJson(
        fixture: ConnectorFixture,
        id: String,
        operation: String = "reminders.list",
        leaseChar: Char = 'a',
        createdAtSec: Double,
        expiresAtSec: Double,
        claimedAtSec: Double? = null,
        arguments: JSONObject = JSONObject(),
    ): JSONObject =
        JSONObject()
            .put("id", id)
            .put("profile", fixture.profile)
            .put("device_id", fixture.binding.id)
            .put("status", "running")
            .put("lease", leaseChar.toString().repeat(32))
            .put("operation", operation)
            .put("arguments", arguments)
            .put("created_at", createdAtSec)
            .put("expires_at", expiresAtSec)
            .put("result", JSONObject.NULL)
            .apply {
                if (claimedAtSec != null) put("claimed_at", claimedAtSec)
            }

    private fun grantRemindersBackground(
        fixture: ConnectorFixture,
        nowMs: Long,
        allowScreenLocked: Boolean = true,
    ): MobileCapabilityGrant {
        val grant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    grantId = "wake-rem-${UUID.randomUUID()}",
                    subject = fixture.subject,
                    capability = MobileCapability.REMINDERS,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = true,
                    allowScreenLocked = allowScreenLocked,
                    nowWallMs = nowMs,
                ),
            )
        return MobileGrantStore.forContext(fixture.app).upsert(grant)
    }

    private fun restoreFreshColdStartBinding(
        fixture: ConnectorFixture,
        phoneLock: PhoneLock,
        clockWallMs: () -> Long,
    ): ConnectorBackgroundBinding? {
        // Drop in-memory binding/runtime refs while preserving persisted disk state (in-process reload).
        MobileConnectorBackgroundRegistry.clearBinding(clearPersisted = false)
        return MobileConnectorBackgroundRegistry.restoreOrCurrentBinding(
            context = fixture.app,
            expectedDeviceId = fixture.binding.id,
            expectedProfile = fixture.profile,
            accountResolver = { fixture.account },
            phoneLockFactory = { phoneLock },
            availableCalendarsResolver = { emptyMap() },
            writableCalendarIdsResolver = { emptySet() },
            clockWallMs = clockWallMs,
        )
    }

    @SuppressLint("RestrictedApi")
    @Test
    fun persistedQuotaExhaustionAllowsColdStartWakeToExecuteOnceAndRecordSingleReceipt() =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val clockMs = AtomicLong(System.currentTimeMillis())
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            ConnectorFgsQuotaStore.forContext(app).clear()
            LoopbackRelayWakeServer(clockWallMs = { clockMs.get() }, wakeTtlMs = wakeTtlMs).use { relay ->
                newConnectorFixture(app).use { fixture ->
                    grantRemindersBackground(fixture, clockMs.get(), allowScreenLocked = true)

                    // Persist API 35+ 6h/24h dataSync quota exhaustion to real SharedPreferences.
                    val persistedQuota =
                        ConnectorFgsQuotaStore
                            .forContext(app)
                            .markExhausted(
                                nowWallMs = clockMs.get(),
                                fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                            )
                    assertNotNull(persistedQuota)
                    // Simulate fresh process restart: clear in-memory refs, re-read quota from disk.
                    MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
                    MobileConnectorBackgroundRegistry.clearBinding(clearPersisted = false)
                    val freshQuotaStore = ConnectorFgsQuotaStore.forContext(app)
                    assertTrue(freshQuotaStore.isExhausted(clockMs.get()))
                    assertTrue(
                        MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(
                            quotaStore = freshQuotaStore,
                            nowWallMs = clockMs.get(),
                            sdkIntProvider = { 35 },
                        ),
                    )

                    val nowSec = clockMs.get() / 1_000.0
                    val reqJson =
                        connectorRequestJson(
                            fixture = fixture,
                            id = "req-wake-once-1",
                            createdAtSec = nowSec - 5.0,
                            expiresAtSec = nowSec + 295.0,
                            leaseChar = 'b',
                        )
                    fixture.enqueueRequest(reqJson)

                    // Relay queues silent wake over loopback ServerSocket HTTP/1.1.
                    assertEquals(200, relay.postWake(fixture.binding.id, fixture.profile, clockMs.get()))
                    val wakeData = requireNotNull(relay.fetchNextWakeData())
                    assertEquals("1", wakeData[EXTRA_CONNECTOR_WAKE_FLAG])
                    assertEquals(fixture.binding.id, wakeData[EXTRA_CONNECTOR_WAKE_DEVICE_ID])

                    val lock = FakePhoneLock(initialUnlocked = false)
                    val scheduler = RecordingWorkScheduler()
                    val dispatchOutcome =
                        MobileConnectorWakeHandler.handleFcmData(
                            context = app,
                            data = wakeData,
                            senderAuthorized = true,
                            scheduler = scheduler,
                            bindingProvider = {
                                restoreFreshColdStartBinding(fixture, lock) { clockMs.get() }
                            },
                            nudgeRunningService = { false },
                            clockWallMs = { clockMs.get() },
                        )
                    assertEquals(
                        ConnectorWakeDispatchOutcome.EnqueuedExpeditedWorker(connectorWakeWorkName(fixture.binding.id)),
                        dispatchOutcome,
                    )
                    assertEquals(1, scheduler.oneTimeCalls.size)
                    val enqueuedRequest = scheduler.oneTimeCalls.single().third
                    assertTrue(enqueuedRequest.workSpec.expedited)
                    assertEquals(MobileConnectorWakeWorker::class.java.name, enqueuedRequest.workSpec.workerClassName)
                    assertEquals(
                        fixture.binding.id,
                        enqueuedRequest.workSpec.input.getString(EXTRA_CONNECTOR_WAKE_DEVICE_ID),
                    )

                    // Re-restore fresh cold-start binding reading persisted SharedPreferences & MobileGrantStore.
                    val wakeBinding = requireNotNull(restoreFreshColdStartBinding(fixture, lock) { clockMs.get() })
                    val payload = requireNotNull(parseConnectorWakePayload(wakeData))
                    val firstRun =
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = payload,
                            binding = wakeBinding,
                            clockWallMs = { clockMs.get() },
                        )
                    assertEquals(ConnectorWakeRunResult.Processed(1), firstRun)
                    assertEquals(1, relay.wakeRequestsReceived.get())
                    assertEquals(1, fixture.pendingClaims.get())
                    assertEquals(1, fixture.resultSubmits.get())
                    val submitted = requireNotNull(fixture.submittedRecords.poll())
                    assertEquals("req-wake-once-1", submitted.getString("id"))
                    assertEquals("succeeded", submitted.getString("status"))

                    val receipts = MobileReceiptLog(app, fixture.scope, fixture.profile)
                    val expectedTask =
                        MobileTask(
                            id = "req-wake-once-1",
                            lease = "b".repeat(32),
                            operation = "reminders.list",
                            arguments = JSONObject(),
                            expiresAt = nowSec + 295.0,
                        )
                    assertFalse(receipts.hasPending)
                    assertNotNull(receipts.previous(fixture.binding, expectedTask))

                    // Duplicate wake delivery re-offering the exact same request ID must never execute twice.
                    fixture.enqueueRequest(reqJson)
                    val duplicateRun =
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = payload,
                            binding = requireNotNull(restoreFreshColdStartBinding(fixture, lock) { clockMs.get() }),
                            clockWallMs = { clockMs.get() },
                        )
                    assertEquals(ConnectorWakeRunResult.Processed(0), duplicateRun)
                    assertEquals(1, fixture.resultSubmits.get())

                    // After the 24h rolling window expires, quota clears automatically on cold read.
                    assertFalse(
                        MobileConnectorBackgroundRegistry.isConnectorFgsUnavailable(
                            quotaStore = ConnectorFgsQuotaStore.forContext(app),
                            nowWallMs = clockMs.get() + CONNECTOR_FGS_QUOTA_WINDOW_MS,
                            sdkIntProvider = { 35 },
                        ),
                    )
                    assertNull(ConnectorFgsQuotaStore.forContext(app).activeState(clockMs.get() + CONNECTOR_FGS_QUOTA_WINDOW_MS))
                }
            }
        }

    @Test
    fun pausedRevokedScreenLockedUnsupportedAndExpiredWakesNeverExecute() =
        runBlocking {
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val clockMs = AtomicLong(System.currentTimeMillis())
            MobileConnectorBackgroundRegistry.resetFgsAvailabilityForTest()
            LoopbackRelayWakeServer(clockWallMs = { clockMs.get() }, wakeTtlMs = wakeTtlMs).use { relay ->
                newConnectorFixture(app).use { fixture ->
                    val grantStore = MobileGrantStore.forContext(app)
                    grantRemindersBackground(fixture, clockMs.get(), allowScreenLocked = true)
                    val payload = ConnectorWakePayload(deviceId = fixture.binding.id, profile = fixture.profile)
                    val wakeData =
                        mapOf(
                            EXTRA_CONNECTOR_WAKE_FLAG to "1",
                            EXTRA_CONNECTOR_WAKE_DEVICE_ID to fixture.binding.id,
                            EXTRA_CONNECTOR_WAKE_PROFILE to fixture.profile,
                        )
                    val nowSec = clockMs.get() / 1_000.0

                    // 1. Explicit pause blocks restore, dispatch, and wake execution with zero claims.
                    MobileRegistration(app, fixture.scope, fixture.profile, false).setPaused(true)
                    fixture.enqueueRequest(
                        connectorRequestJson(fixture, "req-paused", createdAtSec = nowSec, expiresAtSec = nowSec + 200.0),
                    )
                    val pausedScheduler = RecordingWorkScheduler()
                    assertNull(restoreFreshColdStartBinding(fixture, FakePhoneLock(true)) { clockMs.get() })
                    assertEquals(
                        ConnectorWakeDispatchOutcome.IgnoredNotEligible,
                        MobileConnectorWakeHandler.handleFcmData(
                            context = app,
                            data = wakeData,
                            senderAuthorized = true,
                            scheduler = pausedScheduler,
                            bindingProvider = {
                                restoreFreshColdStartBinding(fixture, FakePhoneLock(true)) { clockMs.get() }
                            },
                            nudgeRunningService = { false },
                            clockWallMs = { clockMs.get() },
                        ),
                    )
                    assertEquals(
                        ConnectorWakeRunResult.SkippedIneligible,
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = payload,
                            binding = restoreFreshColdStartBinding(fixture, FakePhoneLock(true)) { clockMs.get() },
                            clockWallMs = { clockMs.get() },
                        ),
                    )
                    assertTrue(pausedScheduler.oneTimeCalls.isEmpty())
                    assertEquals(0, fixture.pendingClaims.get())
                    assertEquals(0, fixture.resultSubmits.get())
                    fixture.clearPending()
                    MobileRegistration(app, fixture.scope, fixture.profile, false).setPaused(false)

                    // 2. Screen-locked unsupported capability (LOCATION cannot run in background or locked).
                    // REMINDERS stays lock-permitted so executeWakePass actually claims and rejects location.current.
                    val locationPolicy = backgroundPolicyFor(MobileCapability.LOCATION)
                    assertFalse(locationPolicy.supportsBackground)
                    assertFalse(locationPolicy.supportsScreenLocked)
                    val sanitizedLocation =
                        requireNotNull(
                            buildSanitizedEditorGrant(
                                grantId = "loc-sanitized",
                                subject = fixture.subject,
                                capability = MobileCapability.LOCATION,
                                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                                selectedOperations = setOf(MobileOperationType.READ),
                                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                                allowBackground = true,
                                allowScreenLocked = true,
                                nowWallMs = clockMs.get(),
                            ),
                        )
                    assertFalse(sanitizedLocation.allowBackground)
                    assertFalse(sanitizedLocation.allowScreenLocked)
                    grantStore.upsert(sanitizedLocation)
                    fixture.enqueueRequest(
                        connectorRequestJson(
                            fixture = fixture,
                            id = "req-locked-location",
                            operation = "location.current",
                            leaseChar = 'c',
                            createdAtSec = nowSec,
                            expiresAtSec = nowSec + 200.0,
                        ),
                    )
                    val lockedBinding =
                        requireNotNull(restoreFreshColdStartBinding(fixture, FakePhoneLock(false)) { clockMs.get() })
                    assertEquals(
                        ConnectorWakeRunResult.Processed(0),
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = payload,
                            binding = lockedBinding,
                            clockWallMs = { clockMs.get() },
                        ),
                    )
                    assertEquals(1, fixture.pendingClaims.get())
                    assertEquals(0, fixture.resultSubmits.get())
                    MobileConnectorBackgroundRegistry.clearForegroundHandoff(fixture.subject)
                    fixture.clearPending()

                    // 3. Expired request (>300s TTL) and expired relay wake never execute.
                    assertEquals(200, relay.postWake(fixture.binding.id, fixture.profile, clockMs.get() - wakeTtlMs - 1_000L))
                    assertNull(relay.fetchNextWakeData())
                    val unlockedBinding =
                        requireNotNull(restoreFreshColdStartBinding(fixture, FakePhoneLock(true)) { clockMs.get() })
                    fixture.enqueueRequest(
                        connectorRequestJson(
                            fixture = fixture,
                            id = "req-expired-ttl",
                            operation = "reminders.list",
                            leaseChar = 'd',
                            createdAtSec = nowSec - 360.0,
                            expiresAtSec = nowSec - 60.0,
                            claimedAtSec = nowSec - 360.0,
                        ),
                    )
                    assertEquals(
                        ConnectorWakeRunResult.Processed(0),
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = payload,
                            binding = unlockedBinding,
                            clockWallMs = { clockMs.get() },
                        ),
                    )
                    assertEquals(2, fixture.pendingClaims.get())
                    assertEquals(0, fixture.resultSubmits.get())
                    fixture.clearPending()

                    // 4. Revoked grant blocks restore, dispatch, and execution permanently.
                    grantStore.revokeSubject(fixture.subject, clockMs.get())
                    val revokedScheduler = RecordingWorkScheduler()
                    assertNull(restoreFreshColdStartBinding(fixture, FakePhoneLock(true)) { clockMs.get() })
                    assertEquals(
                        ConnectorWakeDispatchOutcome.IgnoredNotEligible,
                        MobileConnectorWakeHandler.handleFcmData(
                            context = app,
                            data = wakeData,
                            senderAuthorized = true,
                            scheduler = revokedScheduler,
                            bindingProvider = {
                                restoreFreshColdStartBinding(fixture, FakePhoneLock(true)) { clockMs.get() }
                            },
                            nudgeRunningService = { false },
                            clockWallMs = { clockMs.get() },
                        ),
                    )
                    assertEquals(
                        ConnectorWakeRunResult.SkippedIneligible,
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = payload,
                            binding = null,
                            clockWallMs = { clockMs.get() },
                        ),
                    )
                    assertTrue(revokedScheduler.oneTimeCalls.isEmpty())
                    assertEquals(2, fixture.pendingClaims.get())
                    assertEquals(0, fixture.resultSubmits.get())
                }
            }
        }
}
