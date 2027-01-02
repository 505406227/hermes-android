package app.hermes.android

import android.content.Context
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal object CrossPidImageDropSupport {
    const val STATE_FILE = "w20_crosspid_image_drop.json"
    const val SERVER_FILE = "w20_crosspid_server_receipt.json"
    const val SESSION_ID = "sess-crosspid-img"
    const val SUBMISSION_ID = "sub-crosspid-img-1"
    const val PENDING_TEXT = "跨进程图片草稿验证"
    const val PROFILE = "default"
    private const val PNG_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    private val submitMethods =
        setOf("prompt.submit", "session.steer", "prompt.btw", "prompt.background", "slash.exec")

    fun pngBytes(): ByteArray = Base64.getDecoder().decode(PNG_BASE64)

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun stateFile(context: Context): File = File(context.applicationContext.filesDir, STATE_FILE)

    fun serverFile(context: Context): File = File(context.applicationContext.filesDir, SERVER_FILE)

    fun emptyIndexSnapshot(): SavedSessionIndexSnapshot =
        SavedSessionIndexSnapshot(
            entries = emptyList(),
            source = SavedSessionSource.V2,
            hasRawV2Key = true,
            hasLegacyKeys = false,
        )

    fun startServer(
        identity: NativeAccountIdentity,
        onImageDrop: (String) -> Unit,
        onSubmit: (String) -> Unit,
    ): Pair<MockWebServer, OkHttpClient> {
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
                        path.endsWith("/api/auth/me") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody(
                                    JSONObject()
                                        .put("authenticated", true)
                                        .put("user_id", identity.userId)
                                        .put("provider", identity.provider)
                                        .toString(),
                                )
                        path.endsWith("/api/profiles/active") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"current":"default","active":"default"}""")
                        path.endsWith("/api/profiles") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"profiles":[{"name":"default"}]}""")
                        path.endsWith("/api/auth/ws-ticket") ->
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "application/json")
                                .setBody("""{"ticket":"synth_ticket_crosspid","ttl_seconds":60}""")
                        path.endsWith("/api/ws") ->
                            MockResponse()
                                .addHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                                .withWebSocketUpgrade(
                                    object : WebSocketListener() {
                                        override fun onOpen(
                                            webSocket: WebSocket,
                                            response: Response,
                                        ) {
                                            webSocket.send(
                                                JSONObject()
                                                    .put("jsonrpc", "2.0")
                                                    .put("method", "event")
                                                    .put(
                                                        "params",
                                                        JSONObject()
                                                            .put("type", "gateway.ready")
                                                            .put(
                                                                "payload",
                                                                JSONObject().put("session_authority", true),
                                                            ),
                                                    ).toString(),
                                            )
                                        }

                                        override fun onMessage(
                                            webSocket: WebSocket,
                                            text: String,
                                        ) {
                                            val req = JSONObject(text)
                                            val method = req.getString("method")
                                            val params = req.optJSONObject("params") ?: JSONObject()
                                            if (method in submitMethods) {
                                                onSubmit(method)
                                                webSocket.cancel()
                                                return
                                            }
                                            when (method) {
                                                "image.attach_bytes" -> {
                                                    onImageDrop(params.optString("content_base64"))
                                                    webSocket.cancel()
                                                }
                                                "profiles.list" ->
                                                    webSocket.send(
                                                        ack(
                                                            req,
                                                            JSONObject().put(
                                                                "profiles",
                                                                JSONArray().put(JSONObject().put("name", "default")),
                                                            ),
                                                        ),
                                                    )
                                                "session.active_list", "session.list" ->
                                                    webSocket.send(
                                                        ack(req, JSONObject().put("sessions", JSONArray())),
                                                    )
                                                "session.resume" ->
                                                    webSocket.send(
                                                        ack(
                                                            req,
                                                            JSONObject()
                                                                .put("session_id", SESSION_ID)
                                                                .put("stored_session_id", SESSION_ID)
                                                                .put("replay_epoch", "epoch-crosspid")
                                                                .put("last_sequence", 0L)
                                                                .put("subscription_id", "sub-crosspid")
                                                                .put("running", false)
                                                                .put("pending", JSONArray())
                                                                .put("authority_epoch", 1L)
                                                                .put("execution_generation", 1L)
                                                                .put("queue_held", false),
                                                        ),
                                                    )
                                                "runtime.describe" ->
                                                    webSocket.send(
                                                        ack(
                                                            req,
                                                            JSONObject().put(
                                                                "capabilities",
                                                                JSONArray().put("durable-admission-v1"),
                                                            ),
                                                        ),
                                                    )
                                                "session.detach" ->
                                                    webSocket.send(ack(req, JSONObject().put("detached", true)))
                                                else -> webSocket.send(ack(req, JSONObject()))
                                            }
                                        }
                                    },
                                )
                        else -> MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        return server to client
    }

    private fun ack(
        req: JSONObject,
        result: JSONObject,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", req.get("id"))
            .put("result", result)
            .toString()

    fun memoryCredentials(identity: NativeAccountIdentity): NativeCredentialStore =
        object : NativeCredentialStore {
            private var value: NativeCredentials? =
                NativeCredentials(
                    accessToken = UUID.randomUUID().toString(),
                    refreshToken = UUID.randomUUID().toString(),
                    expiresAtSeconds = System.currentTimeMillis() / 1000L + 3600L,
                    userId = identity.userId,
                    provider = identity.provider,
                )

            override fun read(): NativeCredentials? = value

            override fun write(credentials: NativeCredentials?) {
                value = credentials
            }
        }
}

@RunWith(AndroidJUnit4::class)
class ImageAttachDropPhase1DeviceTest {
    @Test
    fun phase1_uploadImageServerPersistsDropsReplyAndPersistsCheckpoint() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            CrossPidImageDropSupport.stateFile(context).delete()
            CrossPidImageDropSupport.serverFile(context).delete()
            val pid1 = Process.myPid()
            val png = CrossPidImageDropSupport.pngBytes()
            val expectedSha = CrossPidImageDropSupport.sha256Hex(png)
            val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
            val serverUploads = AtomicInteger(0)
            val serverSubmits = AtomicInteger(0)
            val receivedDigest = AtomicReference("")
            val (server, client) =
                CrossPidImageDropSupport.startServer(
                    identity = identity,
                    onImageDrop = { b64 ->
                        val decoded = Base64.getDecoder().decode(b64)
                        val digest = CrossPidImageDropSupport.sha256Hex(decoded)
                        receivedDigest.set(digest)
                        val count = serverUploads.incrementAndGet()
                        val receipt =
                            JSONObject()
                                .put("uploadCount", count)
                                .put("submitCount", serverSubmits.get())
                                .put("persistedSha256", digest)
                                .toString()
                        CrossPidImageDropSupport.serverFile(context).writeText(receipt)
                    },
                    onSubmit = {
                        val count = serverSubmits.incrementAndGet()
                        val receipt =
                            JSONObject()
                                .put("uploadCount", serverUploads.get())
                                .put("submitCount", count)
                                .toString()
                        CrossPidImageDropSupport.serverFile(context).writeText(receipt)
                    },
                )
            val origin =
                okhttp3.HttpUrl
                    .Builder()
                    .scheme("https")
                    .host("127.0.0.1")
                    .port(server.port)
                    .build()
            val api =
                Api(
                    origin,
                    client,
                    HermesNativeAuth(origin, client, CrossPidImageDropSupport.memoryCredentials(identity)),
                )
            val storage = AccountStorageScope.forAccount(origin, identity)
            val prefs = storage.chatPreferences(context)
            val attachmentStore = ComposerAttachmentStore(context)
            val image =
                attachmentStore.importFile(
                    originalName = "crosspid.png",
                    mime = "image/png",
                    size = png.size.toLong(),
                    bytes = png,
                    source = "test://crosspid",
                )
            val owner = NativeUploadOwner(storage.key, CrossPidImageDropSupport.PROFILE)
            var saved = NativeCheckpoint(attachments = listOf(image), uploads = NativeUploadState(owner = owner))
            val gateway = api.nativeGateway.withProfile(CrossPidImageDropSupport.PROFILE)
            val connection = gateway.open(receivePrompts = true, allowSessionControl = true)
            try {
                connection.call(
                    "session.resume",
                    JSONObject().put("session_id", CrossPidImageDropSupport.SESSION_ID),
                )
                val err =
                    runCatching {
                        saved.stageAttachments(
                            sessionId = CrossPidImageDropSupport.SESSION_ID,
                            rpc = { method, params -> connection.uploadAttachment(owner, method, params) },
                            read = attachmentStore::read,
                            retry = null,
                            save = { next ->
                                saved = next
                                val row =
                                    SavedSession(
                                        sid = CrossPidImageDropSupport.SESSION_ID,
                                        updatedAt = System.currentTimeMillis(),
                                        createKey = CrossPidImageDropSupport.SUBMISSION_ID,
                                        pendingText = CrossPidImageDropSupport.PENDING_TEXT,
                                        nativePending = next,
                                        botProfile = CrossPidImageDropSupport.PROFILE,
                                    )
                                prefs
                                    .edit()
                                    .apply {
                                        writeSavedSessionIndex(
                                            this,
                                            listOf(row),
                                            CrossPidImageDropSupport.emptyIndexSnapshot(),
                                            draftStorage = ChatPreferences.of(prefs),
                                        )
                                    }.commit()
                            },
                            allowUpload = { true },
                        )
                    }.exceptionOrNull()
                assertTrue("Expected NativeSubmissionUnconfirmed, got $err", err is NativeSubmissionUnconfirmed)
                assertEquals(image.id, saved.uploads.inFlight)
                assertTrue(saved.uploads.receipts.isEmpty())
                assertFalse(saved.maybeAccepted)
                assertEquals(1, serverUploads.get())
                assertEquals(0, serverSubmits.get())
                assertEquals(expectedSha, receivedDigest.get())
                assertTrue(CrossPidImageDropSupport.serverFile(context).isFile)

                val state =
                    JSONObject()
                        .put("pid1", pid1)
                        .put("origin", origin.toString())
                        .put("userId", identity.userId)
                        .put("provider", identity.provider)
                        .put("storageKey", storage.key)
                        .put("sessionId", CrossPidImageDropSupport.SESSION_ID)
                        .put("pendingText", CrossPidImageDropSupport.PENDING_TEXT)
                        .put("imageId", image.id)
                        .put("expectedPngSha256", expectedSha)
                        .toString()
                CrossPidImageDropSupport.stateFile(context).writeText(state)
            } finally {
                connection.close()
                runCatching { server.shutdown() }.getOrNull()
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
}
