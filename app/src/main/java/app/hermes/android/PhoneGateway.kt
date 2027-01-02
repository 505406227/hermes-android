package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import app.hermes.android.gateway.AccountChallenge
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.CatalogFailure
import app.hermes.android.gateway.GatewayService
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A stable storage/URL namespace. Never discovered, saved as a remote host or resolved by DNS. */
internal val phoneOrigin = "https://on-device.hermes.invalid/".toHttpUrl()

internal class GatewayIssue(
    val reason: String,
) : IOException(reason)

internal class SavedService(
    val id: String,
    val label: String,
    val address: String,
    val model: String,
    val hasKey: Boolean,
    val account: AccountProvider? = null,
    val apiMode: String = Provider.API_MODE_CHAT_COMPLETIONS,
)

internal class ProviderSummary(
    val home: String,
    val profiles: List<SavedService>,
) {
    val configured get() = profiles.firstOrNull()?.model?.isNotBlank() == true
}

/** Minimal binding contract between [PhoneAccess] and an embedded or standalone runtime process. */
internal interface PhoneGatewayBinding : Closeable {
    val alive: Boolean
    val isStandaloneRuntime: Boolean get() = false
    var onLost: (() -> Unit)?

    fun grant(socket: Boolean): String

    fun sampleRelay(
        generation: String,
        subject: String,
        after: Long?,
    ): JSONObject

    suspend fun cancelStartup()

    override fun close()
}

/** One binding to this app's private runtime. A service restart creates a new lease, never a second submit. */
internal class PhoneBinding(
    context: Context,
) : ServiceConnection,
    PhoneGatewayBinding {
    private val app = context.applicationContext
    private val component = ComponentName(app, GatewayService::class.java)
    private val connected = CompletableDeferred<Unit>()
    private var registered = false

    @Volatile private var closed = false

    @Volatile private var remote: IBinder? = null

    @Volatile override var onLost: (() -> Unit)? = null
    private var home = ""

    override val alive: Boolean get() = remote?.isBinderAlive == true && !closed

    suspend fun bind(): ProviderSummary {
        withContext(Dispatchers.IO) {
            synchronized(this@PhoneBinding) {
                if (registered || closed) throw GatewayIssue("closed")
                registered =
                    app.bindService(
                        Intent().setComponent(component),
                        this@PhoneBinding,
                        Context.BIND_AUTO_CREATE,
                    )
                if (!registered) throw GatewayIssue("closed")
            }
        }
        withTimeout(15_000) { connected.await() }
        return settings()
    }

    suspend fun settings(): ProviderSummary =
        withContext(Dispatchers.IO) {
            val info = JSONObject(call(PhoneProtocol.SETTINGS))
            val next = info.getString("instance")
            if (!PhoneProtocol.instance.matches(next) || home.isNotEmpty() && home != next) {
                throw GatewayIssue("changed")
            }
            home = next
            val entries = info.getJSONArray("profiles")
            val saved =
                List(entries.length()) { index ->
                    val item = entries.getJSONObject(index)
                    SavedService(
                        item.getString("id"),
                        item.getString("label"),
                        item.getString("base"),
                        item.getString("model"),
                        item.getBoolean("hasKey"),
                        AccountProvider.forId(item.optString("account")),
                        Provider.normalizeApiMode(item.optString("apiMode")),
                    )
                }
            ProviderSummary(home, saved)
        }

    private fun profile(
        id: String,
        base: String,
        token: String,
        reuse: Boolean,
        mode: String?,
    ) = JSONObject()
        .put("id", id)
        .put("base", base)
        .put("key", token)
        .put("reuse", reuse)
        .put("apiMode", mode)

    suspend fun convertDocument(id: String) =
        withContext(Dispatchers.IO) {
            check(PhoneProtocol.instance.matches(id))
            check(call(PhoneProtocol.DOCUMENT, id) == "ok")
        }

    suspend fun discover(
        id: String,
        base: String,
        token: String,
        reuse: Boolean,
        mode: String? = null,
    ): List<String> =
        withContext(Dispatchers.IO) {
            val request = UUID.randomUUID().toString().replace("-", "")
            val data = profile(id, base, token, reuse, mode).put("request", request)
            val payload =
                suspendCancellableCoroutine<String> { continuation ->
                    continuation.invokeOnCancellation {
                        // Never perform a synchronous binder transaction on the cancelling UI thread.
                        Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                            runCatching { call(PhoneProtocol.CANCEL_MODELS, request) }
                        }
                    }
                    if (continuation.isActive) {
                        continuation.resumeWith(runCatching { call(PhoneProtocol.MODELS, data.toString()) })
                    }
                }
            val response = JSONObject(payload)
            if (response.has("issue")) {
                val issue =
                    ServiceIssue.entries.firstOrNull { it.name == response.getString("issue") }
                        ?: ServiceIssue.INVALID_RESPONSE
                throw CatalogFailure(issue, response.optLong("retryAfterMs", 0L).takeIf { it > 0 })
            }
            val result = response.getJSONArray("models")
            List(result.length()) { result.getString(it) }
        }

    suspend fun signIn(
        provider: AccountProvider,
        onCode: (AccountChallenge) -> Unit,
    ): String {
        stop()
        val id =
            java.util.UUID
                .randomUUID()
                .toString()
                .replace("-", "")
        val request = JSONObject().put("id", id).put("provider", provider.slug).toString()
        var shown = false
        try {
            var response = withContext(Dispatchers.IO) { JSONObject(call(PhoneProtocol.ACCOUNT_START, request)) }
            while (true) {
                when (val status = response.getString("status")) {
                    "starting" -> Unit
                    "code" ->
                        if (!shown) {
                            onCode(AccountChallenge.read(provider, response))
                            shown = true
                        }
                    "approved" -> return response.getString("id").also { check(PhoneProtocol.instance.matches(it)) }
                    "denied", "expired" -> throw GatewayIssue(status)
                    else -> throw GatewayIssue("login")
                }
                delay(if (shown) 850 else 420)
                response = withContext(Dispatchers.IO) { JSONObject(call(PhoneProtocol.ACCOUNT_POLL, id)) }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { call(PhoneProtocol.ACCOUNT_FINISH, id) } }
        }
    }

    suspend fun configure(
        id: String,
        label: String,
        base: String,
        model: String,
        token: String,
        reuse: Boolean,
        mode: String? = null,
    ) {
        stop()
        withContext(Dispatchers.IO) {
            val data = profile(id, base, token, reuse, mode).put("model", model).put("label", label)
            call(PhoneProtocol.CONFIGURE, data.toString())
        }
    }

    suspend fun forget(id: String) {
        stop()
        withContext(Dispatchers.IO) { call(PhoneProtocol.FORGET, id) }
    }

    override suspend fun cancelStartup() {
        withContext(Dispatchers.IO) { call(PhoneProtocol.STOP) }
    }

    private suspend fun stop() =
        withContext(Dispatchers.IO) {
            call(PhoneProtocol.STOP)
            withTimeout(45_000) {
                while (JSONObject(call(PhoneProtocol.STATE)).getString("state") == PhoneProtocol.STOPPING) delay(300)
            }
        }

    suspend fun start(progress: (String) -> Unit): PhoneAccess {
        withContext(Dispatchers.IO) { call(PhoneProtocol.START) }
        var relayGeneration: String? = null
        val port =
            withTimeout(320_000) {
                var result = 0
                while (result == 0) {
                    val info = withContext(Dispatchers.IO) { JSONObject(call(PhoneProtocol.STATE)) }
                    when (val state = info.getString("state")) {
                        PhoneProtocol.UNPACKING, PhoneProtocol.STARTING -> progress(state)
                        PhoneProtocol.RUNNING -> {
                            result = info.getInt("port")
                            relayGeneration =
                                (info.opt("relayGeneration") as? String)
                                    ?.takeIf(PhoneProtocol.instance::matches)
                        }
                        else -> throw GatewayIssue(state)
                    }
                    if (result == 0) delay(450)
                }
                result
            }
        return PhoneAccess(home, port, this, relayGeneration)
    }

    override fun sampleRelay(
        generation: String,
        subject: String,
        after: Long?,
    ): JSONObject {
        val request = JSONObject().put("generation", generation).put("subject", subject)
        if (after != null) request.put("cursor", after)
        return JSONObject(call(PhoneProtocol.RELAY_SAMPLE, request.toString()))
    }

    override fun onServiceConnected(
        name: ComponentName,
        service: IBinder,
    ) {
        synchronized(this) {
            if (name != component || closed || connected.isCompleted) return
            remote = service
            connected.complete(Unit)
        }
    }

    private fun lost() {
        remote = null
        connected.completeExceptionally(GatewayIssue("closed"))
        if (!closed) onLost?.invoke()
    }

    override fun onServiceDisconnected(name: ComponentName) = lost()

    override fun onBindingDied(name: ComponentName) = lost()

    override fun onNullBinding(name: ComponentName) = lost()

    override fun grant(socket: Boolean): String =
        call(if (socket) PhoneProtocol.SOCKET else PhoneProtocol.HTTP).also {
            if (!PhoneProtocol.ticket.matches(it)) throw IOException("invalid grant")
        }

    private fun call(
        code: Int,
        input: String? = null,
    ): String {
        val binder = remote ?: throw GatewayIssue("closed")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PhoneProtocol.DESCRIPTOR)
            data.writeString(home)
            if (input != null) data.writeString(input)
            if (closed || !binder.transact(code, data, reply, 0)) throw GatewayIssue("closed")
            reply.readException()
            if (closed || binder !== remote) throw GatewayIssue("closed")
            return reply.readString()?.takeIf {
                it.length <=
                    if (code == PhoneProtocol.MODELS || code == PhoneProtocol.SETTINGS) 196608 else 4096
            }
                ?: throw GatewayIssue("protocol")
        } catch (_: Exception) {
            throw GatewayIssue(if (code == PhoneProtocol.CONFIGURE) "config" else "closed")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        onLost = null
        remote = null
        if (registered) app.unbindService(this)
        registered = false
    }
}

/** The virtual URL gives existing request builders a stable origin even when a port changes. */
internal fun localTarget(
    request: HttpUrl,
    port: Int,
): HttpUrl {
    if (port !in 1..65535 ||
        request.resolve("/") != phoneOrigin ||
        request.fragment != null ||
        !request.encodedPath.startsWith("/api/") ||
        request.encodedPath.startsWith("/api/auth/")
    ) {
        throw IOException("invalid gateway route")
    }
    return request
        .newBuilder()
        .scheme("http")
        .host("127.0.0.1")
        .port(port)
        .build()
}

internal class PhoneWriteAttempt {
    val sent = AtomicBoolean()
}

internal fun tagPhoneWriteAttempt(request: Request): Request =
    if (request.method !in setOf("GET", "HEAD")) {
        request.newBuilder().tag(PhoneWriteAttempt::class.java, PhoneWriteAttempt()).build()
    } else {
        request
    }

internal fun verifyPhoneWriteAttempt(request: Request) {
    val attempt = request.tag(PhoneWriteAttempt::class.java)
    if (attempt != null && !attempt.sent.compareAndSet(false, true)) {
        throw IOException("写入请求已发送，请核对结果")
    }
}

internal class PhoneAccess(
    home: String,
    private val port: Int,
    val binding: PhoneGatewayBinding,
    relayGeneration: String? = null,
) {
    private val owner = NativeAccountIdentity(home, "device")
    private val transport =
        OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

    @Volatile private var active = true
    val identity: NativeAccountIdentity? get() = owner.takeIf { active }
    val services = ServiceAvailability(local = true)
    val relay =
        relayGeneration?.let { generation ->
            RelayMonitor(services, generation, { subject, after -> binding.sampleRelay(generation, subject, after) })
        }
    val client: OkHttpClient =
        transport
            .newBuilder()
            .addInterceptor { chain -> services.observeHermes(chain, phoneOrigin) }
            .addInterceptor { chain ->
                val request = chain.request()
                val url = localTarget(request.url, port)
                if (!active ||
                    request.header("Authorization") != null ||
                    request.header("Cookie") != null ||
                    request.header("Host") != null ||
                    request.header("Upgrade") != null
                ) {
                    throw IOException("invalid local context")
                }
                val token = binding.grant(false)
                val next =
                    tagPhoneWriteAttempt(
                        request
                            .newBuilder()
                            .url(url)
                            .header("Connection", "close")
                            .header("X-Hermes-Gateway-Ticket", token)
                            .build(),
                    )
                if (!active) throw IOException("gateway closed")
                val response = chain.proceed(next)
                if (!active || response.code == 401) {
                    response.close()
                    throw GatewayGrantExpired()
                }
                response.newBuilder().request(request).build()
            }.addNetworkInterceptor { chain ->
                if (!active) throw IOException("gateway closed")
                verifyNativeWriteGuard(chain.request())
                verifyPhoneWriteAttempt(chain.request())
                chain.proceed(chain.request())
            }.build()

    suspend fun socket(endpoint: HttpUrl): Request =
        withContext(Dispatchers.IO) {
            val url = localTarget(endpoint, port)
            if (!active) throw nativeAuthenticationChanged()
            val token = binding.grant(true)
            if (!active) throw nativeAuthenticationChanged()
            Request
                .Builder()
                .url(url)
                .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.$token")
                .build()
        }

    fun release() {
        active = false
        services.retire()
        transport.dispatcher.cancelAll()
        transport.connectionPool.evictAll()
        binding.close()
    }
}
