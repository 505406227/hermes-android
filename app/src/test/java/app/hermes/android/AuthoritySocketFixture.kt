package app.hermes.android

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

/** Frames pass through the production socket and RPC allowlists. No TCP connection or credentials. */
internal class AuthoritySocketFixture(
    onDevice: Boolean = false,
    stops: StoppedPhoneWork = StoppedPhoneWork(),
    val owner: NativeUploadOwner = NativeUploadOwner("synthetic", "default"),
    val target: RunningTarget = RunningTarget(owner.profile, "a", "epoch", NativeAdmission("turn", 4)),
    private val reply: (String, JSONObject) -> JSONObject = { _, _ -> JSONObject() },
) : WebSocket {
    val frames = mutableListOf<JSONObject>()
    val reverseReplies = mutableListOf<JSONObject>()
    val methods get() = frames.map { it.getString("method") }
    var extraCapabilities = emptyList<String>()
    var durable = true
    var beforeDescribe: () -> Unit = {}
    var errorFor: (String) -> JSONObject? = { null }
    var failBeforeWrite: String? = null
    var dropReply: String? = null
    var imageAttachReply: ((JSONObject) -> JSONObject)? = null
    var resumeSnapshot: JSONObject? = null
    var onBtwSignal: (BtwCompleteSignal) -> Unit = {}
    var onBackgroundSignal: (BackgroundCompleteSignal) -> Unit = {}
    val socket =
        NativeGatewaySocket(
            5_000,
            onUnused = { if (!it.hasConsumers()) it.close() },
            onBtwEvent = { _, signal -> onBtwSignal(signal) },
            onBackgroundEvent = { _, signal -> onBackgroundSignal(signal) },
            profile = owner.profile,
            accountIdentity = owner.accountKey,
            onDevice = onDevice,
            stoppedPhoneWork = stops,
        )
    private val request = Request.Builder().url("http://localhost/").build()

    override fun request() = request

    override fun queueSize() = 0L

    override fun send(bytes: ByteString) = false

    override fun close(
        code: Int,
        reason: String?,
    ) = true

    override fun cancel() = Unit

    fun event(
        type: String,
        payload: JSONObject,
        seq: Int = 1,
        source: RunningTarget? = target,
    ) {
        val event = JSONObject().put("type", type).put("payload", payload)
        if (type != "gateway.ready") {
            event
                .put("session_id", source?.sessionId ?: target.sessionId)
                .put("seq", seq)
                .put("replay_epoch", source?.epoch ?: target.epoch)
            if (source !=
                null
            ) {
                event
                    .put(
                        "admission_id",
                        source.admission.id,
                    ).put("execution_generation", source.admission.generation)
            }
        }
        socket.onMessage(
            this,
            JSONObject()
                .put(
                    "jsonrpc",
                    "2.0",
                ).put("method", "event")
                .put("params", event)
                .toString(),
        )
    }

    suspend fun attach(
        receivePrompts: Boolean = true,
        control: Boolean = false,
        resumedHandshake: Boolean = false,
        sessionAuthority: Boolean = true,
    ): NativeGatewayConnection {
        socket.onOpen(
            this,
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(
                    101,
                ).message(
                    "Switching Protocols",
                ).header("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                .build(),
        )
        event(
            "gateway.ready",
            JSONObject().put("session_authority", sessionAuthority).put("resumed_handshake", resumedHandshake),
        )
        socket.sendHello()
        return socket.acquire(receivePrompts = receivePrompts, allowSessionControl = control).also {
            it.call("session.resume", JSONObject().put("session_id", target.sessionId))
        }
    }

    override fun send(text: String): Boolean {
        val frame = JSONObject(text)
        if (!frame.has("method") && frame.optString("id").startsWith("srq-") && frame.has("result")) {
            reverseReplies += frame
            return true
        }
        val method = frame.getString("method")
        if (method == failBeforeWrite) return false
        frames += frame
        if (method == dropReply) {
            socket.onFailure(this, java.io.IOException("connection closed after write"), null)
            return true
        }
        errorFor(method)?.let { problem ->
            socket.onMessage(
                this,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", frame.get("id"))
                    .put("error", problem)
                    .toString(),
            )
            return true
        }
        val params = frame.getJSONObject("params")
        val answer =
            when (method) {
                "session.resume" ->
                    resumeSnapshot
                        ?: JSONObject()
                            .put(
                                "session_id",
                                target.sessionId,
                            ).put("replay_epoch", target.epoch)
                            .put("last_sequence", 0L)
                            .put("subscription_id", "sub")
                            .put("running", true)
                            .put("execution_generation", target.admission.generation)
                            .put(
                                "pending",
                                JSONArray().put(
                                    JSONObject()
                                        .put(
                                            "ref",
                                            JSONObject().put("session_id", target.sessionId),
                                        ).put(
                                            "admission_id",
                                            target.admission.id,
                                        ).put("execution_generation", target.admission.generation)
                                        .put("status", "started"),
                                ),
                            )
                "session.detach" -> JSONObject().put("detached", true)
                "runtime.describe" -> {
                    beforeDescribe()
                    val base = if (durable) listOf("durable-admission-v1") else emptyList()
                    JSONObject().put("capabilities", JSONArray(base + extraCapabilities))
                }
                "image.attach_bytes" ->
                    imageAttachReply?.invoke(params)
                        ?: JSONObject()
                            .put(
                                "attached",
                                true,
                            ).put("path", "/cache/staged.png")
                            .put("mime", "image/png")
                else -> reply(method, params)
            }
        socket.onMessage(
            this,
            JSONObject()
                .put(
                    "jsonrpc",
                    "2.0",
                ).put("id", frame.get("id"))
                .put("result", answer)
                .toString(),
        )
        return true
    }
}
