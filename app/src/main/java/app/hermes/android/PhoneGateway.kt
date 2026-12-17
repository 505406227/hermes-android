package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import app.hermes.android.gateway.GatewayService
import app.hermes.android.gateway.AccountChallenge
import app.hermes.android.gateway.AccountProvider
import app.hermes.android.gateway.GuideCatalog
import app.hermes.android.gateway.GuidePermission
import app.hermes.android.gateway.PhoneProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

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
)

internal class ProviderSummary(
    val home: String,
    val profiles: List<SavedService>,
) {
    val configured get() = profiles.firstOrNull()?.model?.isNotBlank() == true
}

/** One binding to this app's private runtime. A service restart creates a new lease, never a second submit. */
internal class PhoneBinding(
    context: Context,
) : ServiceConnection,
    Closeable {
    private val app = context.applicationContext
    private val component = ComponentName(app, GatewayService::class.java)
    private val connected = CompletableDeferred<Unit>()
    private var registered = false

    @Volatile private var closed = false

    @Volatile private var remote: IBinder? = null

    @Volatile var onLost: (() -> Unit)? = null
    private var home = ""

    val alive: Boolean get() = remote?.isBinderAlive == true && !closed

    suspend fun bind(): ProviderSummary {
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < 29) throw GatewayIssue("system")
            synchronized(this@PhoneBinding) {
                if (registered || closed) throw GatewayIssue("closed")
                registered = app.bindService(Intent().setComponent(component), this@PhoneBinding, Context.BIND_AUTO_CREATE)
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
            if (!PhoneProtocol.instance.matches(next) || home.isNotEmpty() && home != next) throw GatewayIssue("changed")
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
                    )
                }
            ProviderSummary(home, saved)
        }

    private fun profile(
        id: String,
        base: String,
        token: String,
        reuse: Boolean,
    ) = JSONObject()
        .put("id", id)
        .put("base", base)
        .put("key", token)
        .put("reuse", reuse)

    suspend fun convertDocument(id: String) = withContext(Dispatchers.IO) {
        check(PhoneProtocol.instance.matches(id))
        check(call(PhoneProtocol.DOCUMENT, id) == "ok")
    }

    suspend fun discover(
        id: String,
        base: String,
        token: String,
        reuse: Boolean,
    ): List<String> =
        withContext(Dispatchers.IO) {
            val data = profile(id, base, token, reuse)
            val result = JSONArray(call(PhoneProtocol.MODELS, data.toString()))
            List(result.length()) { result.getString(it) }
        }

    suspend fun signIn(provider: AccountProvider, onCode: (AccountChallenge) -> Unit): String {
        stop()
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val request = JSONObject().put("id", id).put("provider", provider.slug).toString()
        var shown = false
        try {
            var response = withContext(Dispatchers.IO) { JSONObject(call(PhoneProtocol.ACCOUNT_START, request)) }
            while (true) {
                when (val status = response.getString("status")) {
                    "starting" -> Unit
                    "code" -> if (!shown) {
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
    ) {
        stop()
        withContext(Dispatchers.IO) {
            val data = profile(id, base, token, reuse).put("model", model).put("label", label)
            call(PhoneProtocol.CONFIGURE, data.toString())
        }
    }

    suspend fun forget(id: String) {
        stop()
        withContext(Dispatchers.IO) { call(PhoneProtocol.FORGET, id) }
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
        var guideLease: String? = null
        val port =
            withTimeout(320_000) {
                var result = 0
                while (result == 0) {
                    val info = withContext(Dispatchers.IO) { JSONObject(call(PhoneProtocol.STATE)) }
                    when (val state = info.getString("state")) {
                        PhoneProtocol.UNPACKING, PhoneProtocol.STARTING -> progress(state)
                        PhoneProtocol.RUNNING -> {
                            result = info.getInt("port")
                            guideLease = (info.opt("guideLease") as? String)?.takeIf(PhoneProtocol.instance::matches)
                        }
                        else -> throw GatewayIssue(state)
                    }
                    if (result == 0) delay(450)
                }
                result
            }
        return PhoneAccess(home, port, this, guideLease)
    }

    fun supportsGuide(selection: JSONObject): Boolean =
        call(PhoneProtocol.GUIDE_SUPPORT, selection.toString()) == "ok"

    suspend fun guide(selection: JSONObject, stillAllowed: () -> Boolean, image: ByteArray?): String? = withTimeoutOrNull(36_000L) {
        val target = remote ?: return@withTimeoutOrNull null
        val context = currentCoroutineContext()
        val result = CompletableDeferred<String?>()
        val id = UUID.randomUUID().toString().replace("-", "")
        val permission = object : GuidePermission {
            override fun allowed(): Boolean =
                context.isActive && alive && !result.isCompleted && runCatching(stillAllowed).getOrDefault(false)

            override fun answer(text: String?) {
                result.complete(text?.takeIf { allowed() })
            }
        }
        if (!permission.allowed()) return@withTimeoutOrNull null
        try {
            val payload = selection.put("id", id).toString()
            val code = if (image == null) PhoneProtocol.GUIDE_START else PhoneProtocol.GUIDE_IMAGE
            if (call(code, payload, GuidePermission.bind(permission), image = image) != "ok") return@withTimeoutOrNull null
            // No polling over Binder. A changed page can revoke a grant while the provider is thinking.
            while (!result.isCompleted) {
                if (!alive || !stillAllowed()) return@withTimeoutOrNull null
                delay(100L)
            }
            result.await()?.takeIf { alive && stillAllowed() }
        } finally {
            result.cancel()
            // A lease may have just been released while another binding keeps this process alive.
            runCatching { call(PhoneProtocol.GUIDE_CANCEL, id, cancelTarget = target) }
        }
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

    fun grant(socket: Boolean): String =
        call(if (socket) PhoneProtocol.SOCKET else PhoneProtocol.HTTP).also {
            if (!PhoneProtocol.ticket.matches(it)) throw IOException("invalid grant")
        }

    private fun call(
        code: Int,
        input: String? = null,
        callback: IBinder? = null,
        cancelTarget: IBinder? = null,
        image: ByteArray? = null,
    ): String {
        require(cancelTarget == null || code == PhoneProtocol.GUIDE_CANCEL)
        val binder = cancelTarget ?: remote ?: throw GatewayIssue("closed")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(PhoneProtocol.DESCRIPTOR)
            data.writeString(home)
            if (input != null) data.writeString(input)
            if (callback != null) data.writeStrongBinder(callback)
            if (image != null) {
                require(code == PhoneProtocol.GUIDE_IMAGE && image.size in 16..PhoneProtocol.GUIDE_IMAGE_BYTES)
                data.writeByteArray(image)
            }
            if ((closed && cancelTarget == null) || !binder.transact(code, data, reply, 0)) throw GatewayIssue("closed")
            reply.readException()
            if (closed || binder !== remote) throw GatewayIssue("closed")
            return reply.readString()?.takeIf { it.length <= if (code == PhoneProtocol.MODELS || code == PhoneProtocol.SETTINGS) 196608 else 4096 } ?: throw GatewayIssue("protocol")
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

internal class PhoneAccess(
    home: String,
    private val port: Int,
    val binding: PhoneBinding,
    private val guideLease: String?,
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
    @Volatile private var guideCatalog = GuideCatalog()

    fun captureGuideOptions(profile: String, raw: JSONObject) {
        if (active && guideLease != null && profile == "default") guideCatalog = GuideCatalog.read(profile, raw)
    }

    fun guideVision(profile: String, provider: String, model: String): Boolean? {
        val catalog = guideCatalog
        if (!active || !binding.alive || profile != "default" || provider !in catalog.ports) return false
        return catalog.vision(provider, model)
    }

    private fun selection(profile: String, provider: String): JSONObject? {
        if (!active || !binding.alive || guideLease == null || profile != "default") return null
        val port = guideCatalog.ports[provider] ?: return null
        return JSONObject().put("profile", profile).put("provider", provider).put("lease", guideLease).put("relay", port)
    }

    suspend fun supportsGuide(profile: String, provider: String): Boolean = withContext(Dispatchers.IO) {
        val route = selection(profile, provider) ?: return@withContext false
        try {
            binding.supportsGuide(route) && active && guideCatalog.ports[provider] == route.getInt("relay")
        } catch (_: GatewayIssue) {
            false
        }
    }

    suspend fun guideReply(
        profile: String,
        provider: String,
        model: String,
        effort: String,
        prompt: String,
        stillAllowed: () -> Boolean,
        image: ByteArray? = null,
    ): String? = withContext(Dispatchers.IO) {
        val route = selection(profile, provider) ?: return@withContext null
        if (!PhoneProtocol.modelId.matches(model) || (effort.isNotEmpty() && effort !in allowedReasoningEfforts) ||
            prompt.length !in 2..4000 || !stillAllowed()
        ) return@withContext null
        val port = route.getInt("relay")
        if (image != null && (image.size !in 16..PhoneProtocol.GUIDE_IMAGE_BYTES ||
                guideVision(profile, provider, model) == false)
        ) return@withContext null
        try {
            route.put("model", model).put("effort", effort).put("prompt", prompt)
            binding.guide(route, {
                val catalog = guideCatalog
                active && catalog.ports[provider] == port && (image == null || catalog.vision(provider, model) != false) &&
                    stillAllowed()
            }, image)
        } catch (_: GatewayIssue) {
            null
        }
    }

    val client: OkHttpClient =
        transport
            .newBuilder()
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
                    request
                        .newBuilder()
                        .url(url)
                        .header("Connection", "close")
                        .header("X-Hermes-Gateway-Ticket", token)
                        .build()
                if (!active) throw IOException("gateway closed")
                val response = chain.proceed(next)
                if (!active || response.code == 401) {
                    response.close()
                    throw IOException("gateway grant expired")
                }
                response.newBuilder().request(request).build()
            }.addNetworkInterceptor { chain ->
                if (!active) throw IOException("gateway closed")
                verifyNativeWriteGuard(chain.request())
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
        guideCatalog = GuideCatalog()
        transport.dispatcher.cancelAll()
        transport.connectionPool.evictAll()
        binding.close()
    }
}
