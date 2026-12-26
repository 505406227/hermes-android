package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

private const val PASSWORD_PKCE_REDIRECT_URI = "http://127.0.0.1:49152/cb"
private val authCodePattern = Regex("[A-Za-z0-9_-]{1,512}")

/**
 * Single-login ephemeral in-memory CookieJar scoped strictly to the target HTTPS origin.
 * Never persisted to disk and cleared immediately in `finally`.
 */
private class EphemeralOriginCookieJar(
    private val origin: HttpUrl,
) : CookieJar {
    private val lock = Any()
    private val cookies = LinkedHashMap<String, Cookie>()

    override fun saveFromResponse(
        url: HttpUrl,
        cookies: List<Cookie>,
    ) {
        if (!matchesOrigin(url)) return
        synchronized(lock) {
            for (cookie in cookies) {
                val key = "${cookie.name}\u0000${cookie.domain}\u0000${cookie.path}"
                if (cookie.expiresAt < System.currentTimeMillis() || cookie.value.isEmpty()) {
                    this.cookies.remove(key)
                } else {
                    this.cookies[key] = cookie
                }
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!matchesOrigin(url)) return emptyList()
        val now = System.currentTimeMillis()
        return synchronized(lock) {
            cookies.entries.removeAll { it.value.expiresAt < now }
            cookies.values.filter { it.matches(url) }
        }
    }

    fun clear() {
        synchronized(lock) { cookies.clear() }
    }

    private fun matchesOrigin(url: HttpUrl): Boolean = url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port

    override fun toString(): String = "EphemeralOriginCookieJar(redacted)"
}

internal class NativeSignInException(
    message: String,
    val httpCode: Int = 0,
    val issue: ServiceIssue? = httpCode.takeIf { it > 0 }?.let(::httpIssue),
    val retryAfterMs: Long? = null,
    val retryAtMs: Long? = null,
) : IOException(message)

private class AuthHttpFailure(
    val status: Int,
    val retryAfterMs: Long? = null,
) : IOException()

private fun Response.loginFailure() =
    AuthHttpFailure(code, if (code == 429 || code == 503) retryAfterMillis(header("Retry-After"), header("Date")) else null)

private fun IOException.loginTransportFailure(): NativeSignInException {
    val issue = transportIssue(this) ?: ServiceIssue.CONNECTION
    return NativeSignInException(connectionProblem(issue), issue = issue)
}

internal fun JSONObject.matchesNativeAccount(
    expectedUserId: String,
    expectedProvider: String = "nous",
): Boolean =
    expectedUserId.isNotBlank() &&
        expectedProvider.isNotBlank() &&
        opt("provider") == expectedProvider &&
        opt("user_id") == expectedUserId &&
        (!has("authenticated") || opt("authenticated") == true)

internal class HermesLoginProtocol(
    private val origin: HttpUrl,
    transport: OkHttpClient,
    // Mirrors the original Dashboard broker's pending PKCE lifetime.
    private val loginTimeoutMillis: Long = 10 * 60_000L,
) {
    private val http =
        transport
            .newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    private val baseTransport = transport
    private val random = SecureRandom()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    suspend fun fetchAuthProviders(): List<DashboardAuthProviderOption> {
        val request =
            Request
                .Builder()
                .url(requireNotNull(origin.resolve("/api/auth/providers")))
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .get()
                .build()
        return try {
            val raw = http.newCall(request).awaitStrictJson()
            val rows =
                when (raw) {
                    is JSONArray -> raw
                    is JSONObject -> {
                        if ((raw.has("ok") && raw.opt("ok") != true) || !raw.isNull("error")) {
                            throw NativeSignInException("暂时无法获取登录方式", 502)
                        }
                        raw.optJSONArray("providers") ?: throw NativeSignInException("无法获取登录方式，请检查服务器地址。")
                    }
                    else -> throw NativeSignInException("无法获取登录方式，请检查服务器地址。")
                }
            buildList {
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: throw NativeSignInException("无法获取登录方式，请检查服务器地址。")
                    val name =
                        (row.opt("name") as? String)?.trim()?.takeIf(nativeProfileName::matches)
                            ?: throw NativeSignInException("无法获取登录方式，请检查服务器地址。")
                    if (name == "session-token") continue
                    val displayName = (row.opt("display_name") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: name
                    val supportsPassword = name != "nous" && row.opt("supports_password") == true
                    add(DashboardAuthProviderOption(name = name, displayName = displayName, supportsPassword = supportsPassword))
                }
            }.distinctBy { it.name }
        } catch (error: AuthHttpFailure) {
            if (error.status !in
                listOf(404, 405)
            ) {
                throw NativeSignInException("暂时无法获取登录方式", error.status, retryAfterMs = error.retryAfterMs)
            }
            val announced =
                try {
                    supportsNativeLogin()
                } catch (statusError: AuthHttpFailure) {
                    if (statusError.status !in
                        listOf(404, 405)
                    ) {
                        throw NativeSignInException("暂时无法获取登录方式", statusError.status, retryAfterMs = statusError.retryAfterMs)
                    }
                    false
                }
            if (!announced) throw NativeSignInException("此服务器不支持手机登录", 404)
            listOf(DashboardAuthProviderOption("nous", "Nous", supportsPassword = false))
        }
    }

    /**
     * 3-step pure in-memory PKCE password login (zero persisted cookies, zero persisted/logged passwords):
     * 1) `GET /auth/native/authorize?provider=<pw>&...` captures the broker PKCE cookie in memory.
     * 2) `POST /auth/password-login` exchanges credentials + broker cookie for a loopback `next` URL carrying `code` & `state`.
     * 3) `POST /auth/native/token` (cookie-free) exchanges `code` + `code_verifier` for standard Bearer + Refresh tokens.
     */
    suspend fun signInWithPassword(
        provider: String,
        username: String,
        password: CharArray,
    ): NativeCredentials {
        val cleanProvider = provider.trim()
        val cleanUsername = username.trim()
        val ephemeralCookies = EphemeralOriginCookieJar(origin)
        try {
            if (!nativeProfileName.matches(cleanProvider) || cleanProvider == "nous") {
                throw NativeSignInException("请重新选择登录方式")
            }
            if (cleanUsername.isEmpty() || password.isEmpty()) {
                throw NativeSignInException("请输入账号和密码")
            }
            val verifier = randomString()
            val state = randomString()
            val challenge = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
            val ephemeralHttp =
                baseTransport
                    .newBuilder()
                    .apply {
                        interceptors().clear()
                        networkInterceptors().clear()
                    }.cache(null)
                    .cookieJar(ephemeralCookies)
                    .authenticator(Authenticator.NONE)
                    .proxyAuthenticator(Authenticator.NONE)
                    .eventListener(EventListener.NONE)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .build()

            // Step 1: start native PKCE broker session in ephemeral in-memory CookieJar.
            val authorizeUrl =
                requireNotNull(origin.resolve("/auth/native/authorize"))
                    .newBuilder()
                    .addQueryParameter("provider", cleanProvider)
                    .addQueryParameter("redirect_uri", PASSWORD_PKCE_REDIRECT_URI)
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("code_challenge", challenge)
                    .addQueryParameter("state", state)
                    .build()
            val authorizeReq =
                Request
                    .Builder()
                    .url(authorizeUrl)
                    .header("Cache-Control", "no-store")
                    .get()
                    .build()
            ephemeralHttp.newCall(authorizeReq).awaitStatusOnly()

            // Step 2: submit username + password with ephemeral broker cookie, verify returned loopback `next` URL & `state`.
            val loginBody =
                JSONObject()
                    .put("provider", cleanProvider)
                    .put("username", cleanUsername)
                    .put("password", String(password))
                    .put("next", "")
            val loginReq =
                Request
                    .Builder()
                    .url(requireNotNull(origin.resolve("/auth/password-login")))
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-store")
                    .post(OneShotRequestBody(loginBody.toString().encodeToByteArray(), "application/json".toMediaType()))
                    .build()
            val loginReply = ephemeralHttp.newCall(loginReq).awaitJson()
            if (loginReply.opt("ok") != true) {
                throw NativeSignInException("账号或密码不正确，请检查后重试")
            }
            val nextRaw = (loginReply.opt("next") as? String)?.trim().orEmpty()
            val nextUrl = nextRaw.toHttpUrlOrNull() ?: throw NativeSignInException("无法完成授权，请检查服务器地址后重试")
            val expectedRedirect = requireNotNull(PASSWORD_PKCE_REDIRECT_URI.toHttpUrlOrNull())
            if (nextRaw.substringBefore('?').substringBefore('#').contains('@') ||
                nextUrl.scheme != expectedRedirect.scheme ||
                nextUrl.host != expectedRedirect.host ||
                nextUrl.port != expectedRedirect.port ||
                nextUrl.encodedPath != expectedRedirect.encodedPath ||
                nextUrl.username.isNotEmpty() ||
                nextUrl.password.isNotEmpty()
            ) {
                throw NativeSignInException("授权地址不匹配，请检查服务器地址")
            }
            if (nextUrl.queryParameterNames.any { it.equals("error", ignoreCase = true) }) {
                throw NativeSignInException("授权未通过，请重新登录")
            }
            val echoedState =
                nextUrl.queryParameterValues("state").singleOrNull()
                    ?: throw NativeSignInException("授权无效，请重新登录")
            if (!MessageDigest.isEqual(state.encodeToByteArray(), echoedState.encodeToByteArray())) {
                throw NativeSignInException("授权无效，请重新登录")
            }
            val code =
                nextUrl.queryParameterValues("code").singleOrNull()?.takeIf(authCodePattern::matches)
                    ?: throw NativeSignInException("授权无效，请重新登录")

            // Step 3: cookie-free PKCE token exchange via standard /auth/native/token.
            val tokenBody = JSONObject().put("code", code).put("code_verifier", verifier)
            val (tokenJson, headerLoginId) = post("/auth/native/token", tokenBody).awaitJsonWithLoginId()
            val issued = credentials(tokenJson, expectedProvider = cleanProvider, headerLoginId = headerLoginId)
            verifyIdentity(issued)
            return issued
        } catch (error: AuthHttpFailure) {
            throw NativeSignInException(
                when (error.status) {
                    400, 401, 403 -> "账号或密码不正确，请检查后重试"
                    429 -> "登录请求较多，请稍后重试"
                    404, 405 -> "服务器暂不支持账号密码登录"
                    else -> "Hermes 登录服务暂时不可用"
                },
                httpCode = error.status,
                retryAfterMs = error.retryAfterMs,
            )
        } finally {
            ephemeralCookies.clear()
            password.fill('\u0000')
        }
    }

    suspend fun signIn(browser: LoginBrowser): NativeCredentials {
        val caller = currentCoroutineContext().minusKey(Job)
        try {
            if (!withLoginConnection { supportsNativeLogin(it) }) {
                throw NativeSignInException("此服务器未启用 Nous 登录")
            }
            val verifier = randomString()
            val state = randomString()
            val challenge = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))
            val code =
                withContext(Dispatchers.IO) {
                    NativeLoginCallback().use { callback ->
                        val authorize =
                            origin
                                .resolve("/auth/native/authorize")!!
                                .newBuilder()
                                .addQueryParameter("provider", "nous")
                                .addQueryParameter("redirect_uri", callback.url.toString())
                                .addQueryParameter("code_challenge_method", "S256")
                                .addQueryParameter("code_challenge", challenge)
                                .addQueryParameter("state", state)
                                .build()
                        var window: LoginWindow? = null
                        try {
                            withContext(caller) { window = browser.open(authorize, callback::dismiss) }
                            withTimeoutOrNull(loginTimeoutMillis) { callback.receive(state) }
                                ?: throw NativeSignInException("本次登录已超时，请重新登录")
                        } finally {
                            withContext(caller + NonCancellable) { window?.close() }
                        }
                    }
                }
            val body = JSONObject().put("code", code).put("code_verifier", verifier)
            // The status connection can expire while the user authorizes in a browser.
            // Open a new connection for this one-shot code. Never resend a failed exchange.
            return withLoginConnection { exchange ->
                val (tokenJson, headerLoginId) = post("/auth/native/token", body, exchange).awaitJsonWithLoginId()
                val issued = credentials(tokenJson, expectedProvider = "nous", headerLoginId = headerLoginId)
                verifyIdentity(issued, exchange)
                issued
            }
        } catch (error: AuthHttpFailure) {
            throw NativeSignInException(
                when (error.status) {
                    400, 401, 403 -> "本次授权未通过，请重新使用 Nous 登录"
                    429 -> "登录请求较多，请稍后重试"
                    404 -> "此服务器未启用 Nous 登录"
                    else -> "Hermes 登录服务暂时不可用"
                },
                httpCode = error.status,
                retryAfterMs = error.retryAfterMs,
            )
        }
    }

    private suspend fun verifyIdentity(
        issued: NativeCredentials,
        client: OkHttpClient = http,
    ) {
        val request =
            Request
                .Builder()
                .url(origin.resolve("/api/auth/me")!!)
                .header("Authorization", "Bearer ${issued.accessToken}")
                .build()
        val account =
            try {
                client.newCall(request).awaitJson()
            } catch (error: AuthHttpFailure) {
                // Older Dashboards can issue verified Nous tokens without exposing the profile endpoint.
                if (issued.provider == "nous" && (error.status == 404 || error.status == 405)) return
                throw error
            }
        if (!account.matchesNativeAccount(issued.userId, issued.provider)) {
            throw NativeSignInException("账号不匹配，请重新登录")
        }
    }

    // Keep preflight, interactive exchange and unrelated Dashboard traffic independent.
    // TLS close can write a final record, including when the caller is the Android UI thread.
    private suspend fun <T> withLoginConnection(block: suspend (OkHttpClient) -> T): T {
        val pool = ConnectionPool()
        try {
            return block(http.newBuilder().connectionPool(pool).build())
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { pool.evictAll() }
        }
    }

    private suspend fun supportsNativeLogin(client: OkHttpClient = http): Boolean {
        val status =
            try {
                val request =
                    Request
                        .Builder()
                        .url(origin.resolve("/api/status")!!)
                        .header("Cache-Control", "no-store")
                        .build()
                client.newCall(request).awaitJson()
            } catch (error: AuthHttpFailure) {
                if (error.status in 300..399) return false
                throw error
            }
        return status.opt("auth_required") == true &&
            status.optJSONArray("auth_flows").containsValue("native_pkce") &&
            status.optJSONArray("auth_providers").containsValue("nous")
    }

    fun refreshCall(current: NativeCredentials): Call =
        post("/auth/native/refresh", JSONObject().put("refresh_token", current.refreshToken).put("provider", current.provider))

    fun refresh(
        call: Call,
        expectedProvider: String = "nous",
        fallbackLoginId: String? = null,
    ): NativeCredentials? =
        try {
            call.execute().use {
                val (json, headerLoginId) = it.readJsonWithLoginId()
                credentials(json, expectedProvider = expectedProvider, headerLoginId = headerLoginId, fallbackLoginId = fallbackLoginId)
            }
        } catch (error: AuthHttpFailure) {
            if (error.status != 401) throw IOException("Hermes 暂时无法续期登录")
            null
        }

    /**
     * Best-effort remote session revocation (`POST /auth/native/logout`, Hermes v1.1.1 #175946).
     * Never throws and never delays local offline credential wipe; bounded to a 3-second timeout.
     */
    suspend fun logout(credentials: NativeCredentials): Boolean {
        if (credentials.loginId.isNullOrBlank() || (credentials.refreshToken.isEmpty() && credentials.accessToken.isEmpty())) return false
        return withContext(Dispatchers.IO) {
            try {
                withTimeoutOrNull(3_000L) {
                    val logoutClient =
                        http
                            .newBuilder()
                            .callTimeout(3, TimeUnit.SECONDS)
                            .connectTimeout(3, TimeUnit.SECONDS)
                            .readTimeout(3, TimeUnit.SECONDS)
                            .writeTimeout(3, TimeUnit.SECONDS)
                            .build()
                    val body =
                        JSONObject()
                            .put("login_id", credentials.loginId)
                            .put("token", credentials.refreshToken)
                            .put("access_token", credentials.accessToken)
                    val request =
                        Request
                            .Builder()
                            .url(requireNotNull(origin.resolve("/auth/native/logout")))
                            .header("Accept", "application/json")
                            .header("Cache-Control", "no-store")
                            .post(OneShotRequestBody(body.toString().encodeToByteArray(), "application/json".toMediaType()))
                            .build()
                    logoutClient.newCall(request).awaitJson().opt("revoked") == true
                } ?: false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun randomString(): String = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    private fun post(
        path: String,
        body: JSONObject,
        client: OkHttpClient = http,
    ): Call =
        client.newCall(
            Request
                .Builder()
                .url(origin.resolve(path)!!)
                .post(OneShotRequestBody(body.toString().encodeToByteArray(), "application/json".toMediaType()))
                .build(),
        )

    private fun credentials(
        json: JSONObject,
        expectedProvider: String = "nous",
        headerLoginId: String? = null,
        fallbackLoginId: String? = null,
    ): NativeCredentials {
        val access = json.opt("access_token") as? String
        val refresh = if (json.isNull("refresh_token")) "" else json.opt("refresh_token") as? String
        val user = json.opt("user_id") as? String
        val expires = (json.opt("expires_at") as? Number)?.toLong() ?: 0L
        if (json.opt("provider") != expectedProvider ||
            !(json.opt("token_type") as? String).equals("Bearer", ignoreCase = true) ||
            access.isNullOrEmpty() ||
            !access.all { it.code in 33..126 } ||
            refresh == null ||
            user.isNullOrBlank() ||
            expires <= System.currentTimeMillis() / 1000
        ) {
            throw NativeSignInException("登录未完成，请核对服务器地址")
        }
        val loginId =
            cleanLoginId(headerLoginId) ?: cleanLoginId(json.opt("login_id") as? String) ?: cleanLoginId(fallbackLoginId)
        return NativeCredentials(access, refresh.ifBlank { "" }, expires, user, provider = expectedProvider, loginId = loginId)
    }

    private fun cleanLoginId(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl) }

    private fun Response.readJsonWithLoginId(): Pair<JSONObject, String?> {
        val json = readJson()
        return json to cleanLoginId(headers("X-Hermes-Login-Id").singleOrNull())
    }

    private fun JSONArray?.containsValue(value: String): Boolean = this != null && (0 until length()).any { opt(it) == value }

    private fun Response.readJson(): JSONObject {
        if (!isSuccessful) throw loginFailure()
        val source = body.source()
        if (source.request(256 * 1024L + 1)) throw NativeSignInException("登录未完成，请核对服务器地址")
        return try {
            JSONObject(source.readUtf8())
        } catch (_: JSONException) {
            throw NativeSignInException("登录未完成，请核对服务器地址")
        }
    }

    private suspend fun Call.awaitStrictJson(): Any =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWith(Result.failure(e.loginTransportFailure()))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        continuation.resumeWith(
                            runCatching {
                                response.use {
                                    if (!it.isSuccessful) throw it.loginFailure()
                                    val source = it.body.source()
                                    if (source.request(256 * 1024L + 1)) throw NativeSignInException("登录未完成，请核对服务器地址")
                                    StrictJsonReader(source.readUtf8()).read()
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is AuthHttpFailure, is NativeSignInException -> throw error
                                    is JSONException, is IllegalArgumentException ->
                                        throw NativeSignInException("登录未完成，请核对服务器地址")
                                    else -> throw error
                                }
                            },
                        )
                    }
                },
            )
        }

    private suspend fun Call.awaitStatusOnly(): Int =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWith(Result.failure(e.loginTransportFailure()))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        continuation.resumeWith(
                            runCatching {
                                response.use {
                                    if (it.code !in 200..399) throw it.loginFailure()
                                    it.code
                                }
                            },
                        )
                    }
                },
            )
        }

    private suspend fun Call.awaitJson(): JSONObject =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWith(Result.failure(e.loginTransportFailure()))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        continuation.resumeWith(runCatching { response.use { it.readJson() } })
                    }
                },
            )
        }

    private suspend fun Call.awaitJsonWithLoginId(): Pair<JSONObject, String?> =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWith(Result.failure(e.loginTransportFailure()))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        continuation.resumeWith(runCatching { response.use { it.readJsonWithLoginId() } })
                    }
                },
            )
        }
}
