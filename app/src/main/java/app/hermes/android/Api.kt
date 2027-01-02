package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val DEFAULT_HISTORY_TOOL_PREVIEW_CHARS = 1200

open class ApiException(
    message: String,
    val httpCode: Int = 0,
    val retryable: Boolean = false,
    val maybeAccepted: Boolean = false,
    val retryAfterHeader: String? = null,
) : Exception(message)

sealed interface SessionMessagesOutcome {
    data class Success(
        val messages: List<SessionMessage>,
        val hasMore: Boolean,
    ) : SessionMessagesOutcome

    object Unauthorized : SessionMessagesOutcome

    data class Failure(
        val message: String,
        val retryable: Boolean,
        val httpCode: Int = 0,
        internal val retry: Retry? = null,
    ) : SessionMessagesOutcome

    class Retry internal constructor(
        internal val atMs: Long?,
        internal val deferredIssue: ServiceIssue? = null,
        internal val renewingLogin: Boolean = false,
    )
}

class Api internal constructor(
    val origin: HttpUrl,
    transport: OkHttpClient,
    private val auth: HermesNativeAuth?,
    private val photoContext: Context? = null,
    internal val phone: PhoneAccess? = null,
    internal val termuxEndpoint: TermuxEndpointValidation.Accepted? = null,
    private val acceptLanguageProvider: () -> String? = { defaultAcceptLanguageHeader(photoContext) },
) {
    internal constructor(ctx: Context, bridge: PhoneAccess) :
        this(phoneOrigin, bridge.client, null, ctx.applicationContext, bridge)

    constructor(ctx: Context, origin: HttpUrl) :
        this(ctx, origin, DebugLoopbackTransport.configure(ctx, origin, defaultBaseTransport))

    private constructor(ctx: Context, origin: HttpUrl, transport: OkHttpClient) :
        this(origin, transport, HermesNativeAuth.forContext(ctx, origin, transport), ctx.applicationContext)

    companion object {
        internal val defaultBaseTransport: OkHttpClient by lazy { OkHttpClient() }

        fun newIdempotencyKey(): String = UUID.randomUUID().toString().replace("-", "")

        /**
         * Scoped factory for connecting to a user-managed Companion Termux native Hermes Gateway.
         *
         * Only accepts [TermuxEndpointValidation.Accepted]; standard [Api] constructors remain
         * strictly governed by [isAllowedDashboardOrigin]. Enforces `Proxy.NO_PROXY`,
         * `CookieJar.NO_COOKIES`, no redirects, isolated Keystore credentials, and zero
         * `RUN_COMMAND` usage.
         */
        internal fun forCompanionTermux(
            ctx: Context,
            endpoint: TermuxEndpointValidation.Accepted,
            transport: OkHttpClient = defaultBaseTransport,
            canPersistCredentials: () -> Boolean = { true },
        ): Api {
            val sanitized = companionTermuxTransport(transport)
            val appContext = ctx.applicationContext
            return Api(
                origin = endpoint.origin,
                transport = sanitized,
                auth =
                    HermesNativeAuth.forCompanionTermux(
                        ctx = appContext,
                        endpoint = endpoint,
                        transport = sanitized,
                        canPersistCredentials = canPersistCredentials,
                    ),
                photoContext = appContext,
                phone = null,
                termuxEndpoint = endpoint,
            )
        }

        internal fun forCompanionTermux(
            endpoint: TermuxEndpointValidation.Accepted,
            transport: OkHttpClient,
            auth: HermesNativeAuth,
            photoContext: Context? = null,
            acceptLanguageProvider: () -> String? = { defaultAcceptLanguageHeader(photoContext) },
        ): Api {
            require(auth.matchesCompanionTermux(endpoint)) {
                "Companion Termux Api requires HermesNativeAuth scoped to the same validated endpoint"
            }
            return Api(
                origin = endpoint.origin,
                transport = companionTermuxTransport(transport),
                auth = auth,
                photoContext = photoContext?.applicationContext,
                phone = null,
                termuxEndpoint = endpoint,
                acceptLanguageProvider = acceptLanguageProvider,
            )
        }
    }

    internal fun storageScopeFor(account: NativeAccountIdentity): AccountStorageScope =
        termuxEndpoint?.let { AccountStorageScope.forCompanionTermux(it, account) }
            ?: AccountStorageScope.forAccount(origin, account)

    internal val services: ServiceAvailability get() = phone?.services ?: requireNotNull(auth).services
    internal val identity: NativeAccountIdentity? get() = phone?.identity ?: auth?.account
    internal val photoAccount: String? get() = identity?.let { storageScopeFor(it).identity }

    internal fun sentPhotos(): SentPhotoStore? {
        val context = photoContext ?: return null
        return photoAccount?.let { SentPhotoStore(context, it) }
    }

    internal val upgradeOwner get() = auth?.upgradeOwner
    val userId: String? get() = identity?.userId
    val authProvider: String? get() = identity?.provider

    init {
        require((phone == null) == (auth != null) && (phone != null) == (origin == phoneOrigin))
        val allowedOrigin =
            if (termuxEndpoint != null) {
                phone == null &&
                    auth != null &&
                    termuxEndpoint.requiresEndpointAuth &&
                    termuxEndpoint.origin == origin
            } else {
                (origin == phoneOrigin || isAllowedDashboardOrigin(origin)) &&
                    origin.encodedPath == "/" &&
                    origin.query == null &&
                    origin.fragment == null
            }
        require(allowedOrigin)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val rawTransport: OkHttpClient = transport
    internal val baseTransport: OkHttpClient = transport

    private fun acceptLanguageInterceptor(): Interceptor =
        Interceptor { chain ->
            val request = chain.request()
            if (request.header("Accept-Language") != null) {
                return@Interceptor chain.proceed(request)
            }
            val value =
                runCatching { acceptLanguageProvider() }
                    .getOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            if (value == null) {
                chain.proceed(request)
            } else {
                chain.proceed(request.newBuilder().header("Accept-Language", value).build())
            }
        }

    private val baseAuthenticatedClient =
        phone?.client ?: requireNotNull(auth).authenticated(
            transport
                .newBuilder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build(),
        )

    private val client =
        baseAuthenticatedClient
            .newBuilder()
            .addInterceptor(acceptLanguageInterceptor())
            .build()

    internal val nativeGateway =
        (
            if (termuxEndpoint != null) {
                NativeGateway.forCompanionTermux(
                    endpoint = termuxEndpoint,
                    client = client,
                    socketTransport = transport,
                    services = { services },
                    accountActiveSnapshot = { auth?.hasActiveCredentialsSnapshot == true },
                ) {
                    identity?.let { storageScopeFor(it).identity }
                }
            } else {
                NativeGateway(
                    origin,
                    client,
                    socketTransport = transport,
                    phone = phone,
                    services = { services },
                    accountActiveSnapshot = { phone != null || auth?.hasActiveCredentialsSnapshot == true },
                ) {
                    identity?.let { storageScopeFor(it).identity }
                }
            }
        ).also { gateway ->
            photoContext?.let { gateway.installPhoneAccess(it.applicationContext) }
            auth?.register(gateway)
        }

    internal fun scheduledTasks(
        profile: String,
        grant: (() -> Long)? = null,
        authorizedRoomDeliveries: () -> Set<String> = { emptySet() },
        allowItemWrites: Boolean = true,
        automaticReads: Boolean = false,
    ): ScheduledTaskClient {
        val owner = identity
        val issued = grant?.let { runCatching { it() }.getOrNull() }
        val account = owner?.let { storageScopeFor(it).identity }
        return ScheduledTaskClient(
            origin = origin,
            client = client,
            profile = profile,
            allowItemWrites = allowItemWrites && !automaticReads,
            automaticReadAccess = if (automaticReads) WorkspaceReadAccess(this, profile) else null,
            writeGuard =
                NativeWriteGuard {
                    check(owner != null && identity == owner)
                    if (grant != null) check(issued != null && grant() == issued)
                },
            authorizedRoomDeliveries = authorizedRoomDeliveries,
            activation =
                if (photoContext != null && account != null && issued != null) {
                    PausedCronActivation(
                        photoContext.accountPreferences("pausedCron", account),
                        PausedCronGateway(nativeGateway::withPausedCron),
                    )
                } else {
                    null
                },
        )
    }

    internal fun voiceAudio(): VoiceAudioClient =
        VoiceAudioClient(
            origin = origin,
            client = client,
            currentProfile = { nativeGateway.currentProfile },
            services = { services },
            termuxEndpoint = termuxEndpoint,
        )

    /** Dedicated WebSocket transport that never inherits HermesNativeAuth/PhoneGateway interceptors. */
    internal fun standaloneWebSocketTransport(
        expectedAuthGeneration: Long = nativeGateway.authenticationGeneration,
        permitted: () -> Boolean = { true },
    ): OkHttpClient =
        rawTransport
            .newBuilder()
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }.authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .eventListener(EventListener.NONE)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .pingInterval(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                if (!request.header("Upgrade").equals("websocket", ignoreCase = true)) {
                    throw IOException("standalone websocket transport requires Upgrade: websocket")
                }
                if (request.header("Authorization") != null || request.header("Cookie") != null) {
                    throw IOException("standalone websocket transport forbids ambient credentials")
                }
                val authorized =
                    try {
                        hasSession() && nativeGateway.authenticationGeneration == expectedAuthGeneration && permitted()
                    } catch (alreadyWrapped: NativeWriteGuardAbortedException) {
                        throw alreadyWrapped
                    } catch (error: Exception) {
                        throw NativeWriteGuardAbortedException(error)
                    }
                if (!authorized) {
                    throw NativeWriteGuardAbortedException(ApiException("登录或访问权限已变化", 403))
                }
                val url = request.url
                val allowedOrigin =
                    if (phone == null) {
                        url.scheme == origin.scheme &&
                            url.host == origin.host &&
                            url.port == origin.port &&
                            url.username.isEmpty() &&
                            url.password.isEmpty()
                    } else {
                        url.scheme == "http" &&
                            url.host == "127.0.0.1" &&
                            url.username.isEmpty() &&
                            url.password.isEmpty()
                    }
                if (!allowedOrigin) {
                    throw IOException("standalone websocket transport rejects cross-origin target")
                }
                chain.proceed(request)
            }.build()

    internal fun terminalClient(
        serverLabel: String,
        store: TerminalSessionStore?,
        permitted: () -> Boolean = { true },
    ): TerminalClient {
        val expectedAuth = nativeGateway.authenticationGeneration
        return TerminalClient(
            origin = origin,
            httpClient = authenticatedHttpClient,
            wsClient = standaloneWebSocketTransport(expectedAuthGeneration = expectedAuth, permitted = permitted),
            serverLabel = serverLabel,
            store = store,
            services = services,
            phoneSocketRewriter = phone?.let { p -> { endpoint -> p.socket(endpoint) } },
        )
    }

    internal fun botScreenClient(
        profile: String?,
        permitted: () -> Boolean = { true },
    ): BotScreenClient {
        val expectedAuth = nativeGateway.authenticationGeneration
        val cleanProfile =
            profile?.trim()?.takeIf { nativeProfileName.matches(it) && it !in setOf("all", "current") }
                ?: nativeGateway.currentProfile
                ?: "default"
        val route = nativeGateway.withProfile(cleanProfile)
        // Deferred integration hunk: replace callParityTool wrapper with held BotScreenGatewaySession
        // once NativeGateway.openParityToolConnection(cleanProfile, expectedAuth) is wired.
        // Track the profile route's live connection generation instead of falling back to 0L.
        val rpc =
            BotScreenRpcCaller { method, params, beforeSend ->
                nativeGateway.callParityTool(
                    profile = cleanProfile,
                    method = method,
                    params = params,
                    beforeSend = beforeSend,
                )
            }
        return BotScreenClient(
            origin = origin,
            authenticatedClient = authenticatedHttpClient,
            rpc = rpc,
            profile = cleanProfile,
            services = services,
            wsClient = standaloneWebSocketTransport(expectedAuthGeneration = expectedAuth, permitted = permitted),
            rpcGenerationProvider = { route.currentConnectionGeneration },
        )
    }

    internal fun kanban(
        accountKey: String,
        capabilityCache: GatewayCapabilityCache,
    ): KanbanClient =
        KanbanClient(
            origin = origin,
            client = client,
            accountKey = accountKey,
            capabilityCache = capabilityCache,
            authGeneration = { nativeGateway.authenticationGeneration },
            termuxEndpoint = termuxEndpoint,
        )

    internal fun analyticsAndPreview(
        accountKey: String,
        capabilityCache: GatewayCapabilityCache,
        flightScope: CoroutineScope? = null,
    ): AnalyticsAndPreviewClient =
        AnalyticsAndPreviewClient(
            origin = origin,
            client = client,
            accountKey = accountKey,
            capabilityCache = capabilityCache,
            authGeneration = { nativeGateway.authenticationGeneration },
            currentProfile = { nativeGateway.currentProfile },
            flightScope = flightScope,
            termuxEndpoint = termuxEndpoint,
        )

    internal fun cloudDiscovery(): MultiServerAndCloudClient =
        MultiServerAndCloudClient(
            origin = origin,
            authenticatedClient = client,
            termuxEndpoint = termuxEndpoint,
        )

    internal val capabilities = MobileCapabilitiesClient(origin, client) { identity }
    internal val authenticatedHttpClient: OkHttpClient get() = client
    private val sessionsEndpoint = requireNotNull(origin.resolve("/api/sessions"))
    private val recentDirectory = RecentDirectoryClient(sessionsEndpoint, client) { nativeGateway.currentProfile }

    internal fun sessionControl(
        accountKey: String,
        capabilityCache: GatewayCapabilityCache,
        writeCoordinator: SessionWriteCoordinator,
    ): SessionControlClient =
        SessionControlClient(
            origin = origin,
            client = client,
            gateway = nativeGateway,
            accountKey = accountKey,
            capabilityCache = capabilityCache,
            writeCoordinator = writeCoordinator,
            currentProfile = { nativeGateway.currentProfile },
        )

    internal fun routinesInbox(
        accountKey: String,
        capabilityCache: GatewayCapabilityCache,
    ): RoutinesInboxClient =
        RoutinesInboxClient(
            gateway = nativeGateway,
            accountKey = accountKey,
            capabilityCache = capabilityCache,
        )

    fun hasSession(): Boolean = identity != null

    fun cancelLogin() {
        auth?.cancelLogin()
    }

    fun deactivate() {
        auth?.deactivate()
        if (phone != null) {
            nativeGateway.invalidateAuthentication()
            phone.release()
        }
    }

    fun clearSession() {
        auth?.clear()
        if (phone != null) deactivate()
    }

    internal fun clearSessionAndCapture(): NativeCredentials? {
        val captured = auth?.clearAndCapture()
        if (phone != null) deactivate()
        return captured
    }

    internal suspend fun revokeCapturedSession(credentials: NativeCredentials): Boolean = auth?.revokeOnServer(credentials) ?: false

    internal suspend fun signInWithNous(
        browser: LoginBrowser,
        report: (NativeSignInException) -> Unit = {},
    ): String? =
        try {
            requireNotNull(auth).signIn(browser)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: NativeSignInException) {
            report(failure)
            resolveSignInFailureMessage(failure, photoContext?.currentHermesResources())
                ?: "Nous 登录未完成，请重试。"
        } catch (_: IOException) {
            "暂时无法连接 Hermes，请检查网络后重试。"
        } catch (_: Exception) {
            "无法完成登录，请重试。"
        }

    internal suspend fun fetchAuthProviders(): List<DashboardAuthProviderOption> =
        try {
            requireNotNull(auth).fetchAuthProviders()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }

    suspend fun signInWithPassword(
        provider: String,
        username: String,
        password: CharArray,
    ): String? = signInWithPassword(provider, username, password) {}

    internal suspend fun signInWithPassword(
        provider: String,
        username: String,
        password: CharArray,
        report: (NativeSignInException) -> Unit,
    ): String? =
        try {
            requireNotNull(auth).signInWithPassword(provider, username, password)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: NativeSignInException) {
            report(failure)
            resolveSignInFailureMessage(failure, photoContext?.currentHermesResources())
                ?: "账号密码登录未完成，请重试。"
        } catch (_: IOException) {
            "暂时无法连接 Hermes，请检查网络后重试。"
        } catch (_: Exception) {
            "无法完成登录，请重试。"
        } finally {
            password.fill('\u0000')
        }

    internal suspend fun profileHistory(
        owners: Set<String>,
        includeExternal: Boolean,
        preview: (String, List<DirectorySession>) -> Unit,
        forkChildKeys: Set<String> = emptySet(),
    ): Map<String, DirectoryResponse>? {
        // The desktop HTTP grant is scoped to one Bot. Returning null selects the per-Bot loader.
        if (phone != null) return null
        val generation = nativeGateway.authenticationGeneration
        return recentDirectory.profileHistory(owners, includeExternal, preview, forkChildKeys) {
            if (generation != nativeGateway.authenticationGeneration) throw CancellationException("登录状态已变化")
        }
    }

    internal suspend fun refreshHistoryDirectory(
        profile: String,
        read: ProfileDirectoryRead,
        previous: List<DirectorySession>,
        includeExternal: Boolean,
        preview: (List<DirectorySession>) -> Unit = {},
        forkChildKeys: Set<String> = emptySet(),
    ): DirectoryResponse {
        val generation = nativeGateway.authenticationGeneration
        return recentDirectory.refresh(profile, read, previous, includeExternal, preview, forkChildKeys) {
            if (generation != nativeGateway.authenticationGeneration) throw CancellationException("登录状态已变化")
        }
    }

    internal suspend fun loadHistoryDirectory(
        profile: String,
        archivedMode: DirectoryArchivedMode = DirectoryArchivedMode.EXCLUDE,
        includeExternalSources: Boolean = false,
        forkChildKeys: Set<String> = emptySet(),
        beforeSend: () -> Unit = {},
    ): DirectoryResponse {
        val generation = nativeGateway.authenticationGeneration
        return recentDirectory.load(profile, archivedMode, includeExternalSources, forkChildKeys = forkChildKeys) {
            beforeSend()
            if (generation != nativeGateway.authenticationGeneration) throw CancellationException("登录状态已变化")
        }
    }

    /** The normal recent directory deliberately omits an interrupted first message with zero rows. */
    internal suspend fun emptySessionForRecheck(
        profile: String,
        id: String,
        beforeSend: () -> Unit = {},
    ): DirectorySession? {
        val metadata = recentDirectory.metadata(profile, id, beforeSend)
        if (metadata.pageInt("message_count") != 0) return null
        return metadata.directorySession(profile, DirectoryArchivedMode.INCLUDE, allowEmpty = true)
    }

    internal fun historyEndpoint(sessionId: String): HttpUrl =
        sessionsEndpoint
            .newBuilder()
            .addPathSegment(sessionId)
            .addPathSegment("messages")
            .build()

    suspend fun getSessionMessagesOutcome(
        sessionId: String,
        profile: String,
        limit: Int = PAGE_SIZE,
        offset: Int = 0,
        toolPreviewChars: Int = DEFAULT_HISTORY_TOOL_PREVIEW_CHARS,
        inlineImages: Boolean = true,
        beforeSend: () -> Unit = {},
    ): SessionMessagesOutcome {
        val invalid = invalidSessionRoute(profile, nativeGateway.currentProfile, sessionId)
        if (invalid != null) return SessionMessagesOutcome.Failure(invalid, retryable = false)
        if (limit !in 1..500 || offset < 0) return SessionMessagesOutcome.Failure("无效的历史页码", retryable = false)
        val boundedToolPreviewChars = toolPreviewChars.coerceIn(100, 10_000)
        val url =
            historyEndpoint(sessionId)
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("limit", limit.toString())
                .addQueryParameter("offset", offset.toString())
                .addQueryParameter("order", "latest")
                .addQueryParameter("include_compacted", "true")
                .addQueryParameter("tool_preview_chars", boundedToolPreviewChars.toString())
                .apply { if (!inlineImages) addQueryParameter("inline_images", "false") }
                .build()
        val account = identity
        return try {
            beforeSend()
            val body = client.dashboardObject(url, beforeSend)
            beforeSend()
            val page =
                withContext(Dispatchers.IO) {
                    val lookup: PhotoLookup = { row, album ->
                        if (!inlineImages ||
                            account == null ||
                            account != identity
                        ) {
                            null
                        } else {
                            sentPhotos()?.lookup(profile, sessionId)?.invoke(row, album)
                        }
                    }
                    body.checkedHistoryPage(profile, sessionId, limit, offset, lookup)
                }
            if (account == identity) SessionMessagesOutcome.Success(page.messages, page.hasMore) else SessionMessagesOutcome.Unauthorized
        } catch (failure: ApiException) {
            if (failure.httpCode == 401) {
                SessionMessagesOutcome.Unauthorized
            } else {
                failure.historyFailure()
            }
        }
    }

    /** A push is only a hint. Ask this same authenticated Dashboard for
     * immutable physical row ids and server timestamps. Never inline images,
     * hydrate attachments, consult the photo cache or store the transcript. */
    internal suspend fun relayRows(
        event: RelayEvent,
        profile: String,
        onComplete: (Int) -> Unit = {},
        guard: () -> Unit,
    ): List<RelayRow> {
        val sid = event.session
        invalidSessionRoute(profile, nativeGateway.currentProfile, sid)?.let { throw ApiException(it) }
        check(!event.prompt && profile !in setOf("all", "current"))
        val account = requireNotNull(identity)
        val limit = 32
        var offset = 0
        val rows = linkedMapOf<Long, RelayRow>()
        val physicalIds = mutableSetOf<Long>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            guard()
            check(identity == account)
            val start = if (cursor == null) offset else 0
            val url =
                sessionsEndpoint
                    .newBuilder()
                    .addPathSegment(sid)
                    .addPathSegment("messages")
                    .addQueryParameter("profile", profile)
                    .addQueryParameter("limit", limit.toString())
                    .addQueryParameter("offset", start.toString())
                    .apply { cursor?.let { addQueryParameter("before_cursor", it) } }
                    .addQueryParameter("order", "latest")
                    .addQueryParameter("inline_images", "false")
                    .addQueryParameter("include_compacted", "true")
                    .addQueryParameter("tool_preview_chars", "100")
                    .build()
            val page = client.dashboardObject(url).verifiedRelayRows(profile, sid, limit, start)
            guard()
            check(identity == account)
            for (answer in page.answers) {
                val prior = rows.put(answer.id, answer)
                require(prior == null || prior == answer)
            }
            physicalIds.addAll(page.physicalIds)
            if (!page.more) onComplete(physicalIds.size)
            val enough = rows.values.count { it.at < event.created + 1 } >= 48
            if (!page.more || page.oldest < event.created - RELAY_HISTORY_SECONDS || enough) break
            if (page.cursor != null) require(cursors.add(page.cursor))
            cursor = page.cursor
            offset += limit
        } while (offset < 4096)
        return rows.values.toList()
    }

    suspend fun getSession(
        sessionId: String,
        profile: String,
    ): Result<SessionInfo?> =
        try {
            Result.success(recentDirectory.metadata(profile, sessionId).sessionInfo(sessionId))
        } catch (failure: ApiException) {
            if (failure.httpCode == 404) Result.success(null) else Result.failure(failure)
        }

    private fun JSONObject.sessionInfo(sessionId: String) =
        SessionInfo(
            sessionId,
            clean("title").withoutUploadTitle(),
            optInt("message_count"),
            optDouble("last_active", 0.0),
            nativeText("end_reason").ifBlank { null },
            pinned = optBoolean("pinned") || optInt("pinned", 0) == 1,
            archived = optBoolean("archived") || optInt("archived", 0) == 1,
            source = nativeText("source"),
        )

    internal suspend fun relaySession(
        profile: String,
        session: String,
    ): Pair<SessionInfo, Double?> {
        val row = recentDirectory.metadata(profile, session)
        // Null means tracking was never enabled. Zero explicitly marks a
        // session unread. Neither one is evidence that any row was seen.
        val seenAt = (row.opt("last_read_at") as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0 }
        return row.sessionInfo(session) to seenAt
    }

    suspend fun getSessionTitle(
        sessionId: String,
        profile: String,
    ): String? = getSession(sessionId, profile).getOrNull()?.title?.takeIf(String::isNotBlank)
}

private fun invalidSessionRoute(
    profile: String,
    currentProfile: String?,
    id: String? = null,
): String? =
    when {
        !nativeProfileName.matches(profile) -> "此记录缺少有效的 Bot 身份"
        profile == "current" && currentProfile != profile -> "Dashboard 将 current 解释为当前 Bot，无法单独读取这个同名 Bot 的会话"
        id != null && (id.isBlank() || id == "." || id == "..") -> "无效的会话号"
        else -> null
    }

internal class RecentDirectoryClient(
    private val endpoint: HttpUrl,
    private val client: OkHttpClient,
    private val currentProfile: () -> String? = { null },
) {
    suspend fun metadata(
        profile: String,
        sessionId: String,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        invalidSessionRoute(profile, currentProfile(), sessionId)?.let { throw ApiException(it) }
        val url =
            endpoint
                .newBuilder()
                .addPathSegment(sessionId)
                .addQueryParameter("profile", profile)
                .build()
        beforeSend()
        val row = client.dashboardObject(url, beforeSend)
        beforeSend()
        if (row.nativeText("id") != sessionId ||
            ((profile == "current" || row.has("profile")) && row.nativeText("profile") != profile)
        ) {
            throw ApiException("会话信息与所选 Bot 或会话不符", retryable = true)
        }
        return row
    }

    suspend fun profileHistory(
        owners: Set<String>,
        includeExternal: Boolean,
        preview: (String, List<DirectorySession>) -> Unit,
        forkChildKeys: Set<String> = emptySet(),
        checkAccount: () -> Unit = {},
    ): Map<String, DirectoryResponse>? =
        readProfileHistory(owners, includeExternal, preview, forkChildKeys) { offset ->
            checkAccount()
            val builder =
                requireNotNull(endpoint.resolve("/api/profiles/sessions"))
                    .newBuilder()
                    .addQueryParameter("profile", "all")
                    .addQueryParameter("min_messages", "1")
                    .addQueryParameter("archived", DirectoryArchivedMode.INCLUDE.wire)
                    .addQueryParameter("order", "recent")
                    .addQueryParameter("limit", PROFILE_HISTORY_LIMIT.toString())
                    .addQueryParameter("offset", offset.toString())
            if (!includeExternal) builder.addQueryParameter("sources", directDirectorySources.joinToString(","))
            client.dashboardObject(builder.build(), checkAccount).also { checkAccount() }
        }

    suspend fun refresh(
        profile: String,
        read: ProfileDirectoryRead,
        previous: List<DirectorySession>,
        includeExternal: Boolean,
        preview: (List<DirectorySession>) -> Unit = {},
        forkChildKeys: Set<String> = emptySet(),
        checkAccount: () -> Unit = {},
    ): DirectoryResponse {
        suspend fun reconcile() = load(profile, DirectoryArchivedMode.INCLUDE, includeExternal, preview, forkChildKeys, checkAccount)
        if (read.full || read.changed.isEmpty() || read.deleted.isNotEmpty()) return reconcile()
        val rows = previous.filter { it.storedSessionId.sessionProfile() == profile }.associateBy { it.storedSessionId }.toMutableMap()
        for (id in read.changed) {
            val key = profileSessionKey(profile, id)
            val prior = rows[key] ?: return reconcile()
            checkAccount()
            val updated =
                try {
                    metadata(profile, id, checkAccount)
                } catch (failure: ApiException) {
                    if (failure.httpCode == 401) throw failure
                    if (failure.retryable || failure.httpCode in setOf(403, 404, 405)) return reconcile()
                    return DirectoryResponse(Result.failure(failure))
                }
            checkAccount()
            rows[key] = updated.changedDirectoryEntry(profile, prior, includeExternal) ?: return reconcile()
        }
        return DirectoryResponse(Result.success(rows.values.sortedByDescending { it.lastActiveAt }))
    }

    suspend fun load(
        profile: String,
        archivedMode: DirectoryArchivedMode = DirectoryArchivedMode.EXCLUDE,
        includeExternalSources: Boolean = false,
        preview: (List<DirectorySession>) -> Unit = {},
        forkChildKeys: Set<String> = emptySet(),
        checkAccount: () -> Unit = {},
    ): DirectoryResponse =
        loadRecentDirectory(profile, archivedMode, includeExternalSources, preview, forkChildKeys) { offset ->
            checkAccount()
            invalidSessionRoute(profile, currentProfile())?.let { throw ApiException(it) }
            val builder =
                endpoint
                    .newBuilder()
                    .addQueryParameter("profile", profile)
                    .addQueryParameter("min_messages", "1")
                    .addQueryParameter("limit", DIRECTORY_LIMIT.toString())
                    .addQueryParameter("offset", offset.toString())
                    .addQueryParameter("order", "recent")
            if (archivedMode != DirectoryArchivedMode.EXCLUDE) {
                builder.addQueryParameter("archived", archivedMode.wire)
            }
            if (!includeExternalSources) {
                builder.addQueryParameter("sources", directDirectorySources.joinToString(","))
            }
            client.dashboardObject(builder.build(), checkAccount).also { checkAccount() }
        }
}

/** Distinguish a broken connection from an invalid or mismatched Dashboard response. */
internal class DashboardTransportFailure(
    error: IOException,
) : ApiException(
        friendlyMessage(error),
        httpCode = (error as? AuthRefreshBackoffException)?.httpCode ?: 0,
        retryable = true,
        retryAfterHeader =
            (error as? AuthRefreshBackoffException)?.retryAfterMs?.takeIf { it > 0L }?.let {
                ((it + 999L) / 1_000L).toString()
            },
    )

private fun dashboardTransportError(error: IOException): ApiException =
    if (error is AuthRefreshBackoffException) AuthRefreshBackoffApiException(error) else DashboardTransportFailure(error)

internal class DashboardHttpFailure(
    code: Int,
    retryAfter: String?,
    date: String?,
    now: Long = System.nanoTime() / 1_000_000L,
) : ApiException(httpMessage(code), code, retryable = code == 429 || code in 500..599) {
    // Start the wait on receipt. Resuming the caller later must not restart it.
    val retryAtMs = if (code == 429 || code == 503) historyRetryAt(now, retryAfterMillis(retryAfter, date)) else null
}

private fun historyRetryAt(
    now: Long,
    delayMs: Long?,
) = delayMs?.takeIf { it > 0L }?.let { now + it }

internal fun ApiException.historyFailure(now: Long = System.nanoTime() / 1_000_000L): SessionMessagesOutcome.Failure {
    val retry =
        when (this) {
            is ServiceReadDeferred -> SessionMessagesOutcome.Retry(retryAtMs, issue)
            is AuthRefreshBackoffApiException -> SessionMessagesOutcome.Retry(historyRetryAt(now, retryAfterMs), renewingLogin = true)
            is DashboardHttpFailure -> if (httpCode == 429 || retryAtMs != null) SessionMessagesOutcome.Retry(retryAtMs) else null
            else -> null
        }
    return SessionMessagesOutcome.Failure(message.orEmpty(), retryable, httpCode, retry)
}

private suspend fun OkHttpClient.dashboardObject(
    url: HttpUrl,
    beforeSend: (() -> Unit)? = null,
): JSONObject =
    newCall(
        Request
            .Builder()
            .url(url)
            .header("Accept", "application/json")
            .apply { if (beforeSend != null) tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend)) }
            .build(),
    ).awaitResponse(onFailure = ::dashboardTransportError) { response ->
        try {
            if (!response.isSuccessful) {
                throw DashboardHttpFailure(response.code, response.header("Retry-After"), response.header("Date"))
            }
            JSONObject(response.body.string())
        } catch (failure: ApiException) {
            throw failure
        } catch (_: JSONException) {
            throw ApiException("Dashboard 响应格式无效", retryable = true)
        } catch (failure: IOException) {
            throw dashboardTransportError(failure)
        }
    }

internal fun JSONObject.checkedHistoryPage(
    profile: String,
    sessionId: String,
    limit: Int,
    offset: Int,
    photos: PhotoLookup? = null,
): HistoryPage {
    val pagination = optJSONObject("pagination")
    val rows = optJSONArray("messages")
    if (nativeText("profile") != profile ||
        nativeText("session_id") != sessionId ||
        !actionSignalsAgree() ||
        !matchesActionOwner(profile, sessionId) ||
        pagination?.nativeText("order") != "latest" ||
        pagination.pageInt("limit") != limit ||
        pagination.pageInt("offset") != offset ||
        rows == null ||
        rows.length() > limit ||
        (pagination.has("returned") && pagination.pageInt("returned") != rows.length()) ||
        (0 until rows.length()).any { rows.optJSONObject(it) == null }
    ) {
        throw ApiException("暂时无法读取历史消息", retryable = true)
    }
    val hasMore =
        if (pagination.has("has_more")) {
            pagination.opt("has_more") as? Boolean
                ?: throw ApiException("历史分页状态无效。请刷新。", retryable = true)
        } else {
            rows.length() == limit
        }
    if (hasMore && rows.length() == 0) throw ApiException("历史分页内容缺失。请刷新。", retryable = true)
    return HistoryPage(readHistoryRows(rows, photos), hasMore)
}

internal fun JSONObject.pageInt(key: String): Int? =
    when (val number = opt(key)) {
        is Int -> number.takeIf { it >= 0 }
        is Long -> number.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }

internal fun httpMessage(code: Int): String =
    when {
        code == 401 -> "请重新登录"
        code == 403 -> "没有权限"
        code == 404 -> "暂时无法使用"
        code == 429 -> "服务繁忙，稍后再试"
        code in 500..599 -> "服务繁忙，稍后再试"
        else -> "请稍后再试"
    }

private fun friendlyMessage(e: Exception): String =
    when (e) {
        is AuthRefreshBackoffException -> e.message?.takeIf(String::isNotBlank) ?: "Hermes 暂时无法续期登录"
        is SocketTimeoutException -> "等太久了，没收到回复"
        is UnknownHostException -> "网络好像断了"
        is ConnectException -> "连不上服务器"
        is IOException -> "连接中断了"
        else -> "连接失败"
    }

internal fun readHistoryRows(
    arr: JSONArray,
    photos: PhotoLookup? = null,
    fromPreview: Boolean = false,
): List<SessionMessage> {
    val out = ArrayList<SessionMessage>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i)
        if (o == null) continue
        val role = o.clean("role").ifBlank { "assistant" }
        val rowId = o.longOrNull("id") ?: o.longOrNull("message_id") ?: o.longOrNull("row_id")
        if (o.nativeText("display_kind") == "hidden" ||
            o.optJSONObject("display_metadata")?.opt("model_only") == true ||
            role == "system" ||
            role == "developer"
        ) {
            // Preserve the physical row count for offset pagination without exposing model-only content.
            val handoff =
                if (role == "user" &&
                    o.opt("display_kind") == "hidden" &&
                    o.opt("_compressed_summary") == true &&
                    o.isNull("display_content") &&
                    o.nativeInteger("active") == 1L &&
                    o.nativeInteger("compacted") == 0L &&
                    o.nativeInteger("id") == rowId
                ) {
                    (o.opt("session_id") as? String)?.takeIf(String::isNotBlank)
                } else {
                    null
                }
            out.add(SessionMessage(role = "hidden", content = "", serverId = rowId, hiddenHandoffSession = handoff))
            continue
        }
        val kind = displayKind(o)
        val display =
            o.opt("display_content")?.takeUnless { it == JSONObject.NULL }
                ?: if (role == "user" && kind == "steer") storedInterjection(o.nativeText("content")) else null
        val steer = role == "user" && kind == "steer"
        val exposed = display ?: o.opt("content")
        val truncated =
            o.optBoolean("truncated") ||
                o.optBoolean("content_truncated") ||
                o.optBoolean("tool_truncated") ||
                o.optJSONObject("display_metadata")?.optBoolean("truncated") == true
        val photoSteer = if (steer && exposed is String) steerImageHistory(exposed, truncated) else null
        val storedSteer = fromPreview && steer && o.opt("mo_hidden_original_attachments") == true
        val maskedSteer =
            if (steer && display != null && photoSteer == null) {
                val raw = o.nativeText("content")
                steerImageHistory(storedInterjection(raw) ?: raw, truncated)
            } else {
                null
            }
        val projection = photoSteer?.text ?: display
        val visible = if (projection == null) o else JSONObject(o.toString()).put("content", projection)
        val notice = if (role == "assistant") transcriptNotice(messageContent(visible), kind, fromPreview) else null
        val ordered =
            if (role == "assistant" && notice == null) {
                orderedAssistantParts(visible.optJSONArray("content"), fromPreview, truncated)
            } else {
                emptyList()
            }
        val source = visible.opt("content")
        val album = photoSteer ?: if (role == "user" && source is String) nativeImageHistory(source) else null
        val omittedImages = role == "user" && display != null && (o.opt("content") as? String)?.let(::nativeImageHistory) != null
        val preview =
            if (album != null &&
                rowId != null &&
                display == null &&
                photoSteer == null &&
                !o.optBoolean("truncated") &&
                !o.optBoolean("content_truncated") &&
                o.optJSONObject("display_metadata")?.optBoolean("truncated") != true
            ) {
                runCatching { photos?.invoke(rowId, album) }.getOrNull()
            } else {
                null
            }
        val content =
            when {
                notice != null -> notice
                album != null -> preview?.caption ?: album.caption
                ordered.isEmpty() -> messageContent(visible)
                else -> ordered.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
            }
        val historyAttachments =
            if (role == "user" && photoSteer == null && !storedSteer) {
                extractHistoryAttachmentMetadata(o, visible)
            } else {
                HistoryAttachmentMetadata()
            }
        // A flat assistant row that calls tools precedes the final answer. Keep its narration
        // in the process without giving it separate copy, read-aloud or branch actions.
        val toolRequest =
            role == "assistant" &&
                ((o.optJSONArray("tool_calls")?.length() ?: 0) > 0 || (fromPreview && o.opt("mo_interim") == true))
        val bodyParts =
            when {
                !toolRequest || content.isBlank() -> ordered
                ordered.isEmpty() -> listOf(Part.Interim(content.trim()))
                else -> ordered.map { if (it is Part.Text) Part.Interim(it.text) else it }
            }
        val resolvedToolName = o.clean("tool_name").ifBlank { if (role == "tool") o.clean("name").ifBlank { null } else null }
        val toolOutcome =
            if (role == "tool") {
                val previewOutcome = if (fromPreview) nativeToolOutcomeFromPreviewStatus(o.clean("mo_tool_status")) else null
                val explicitError = o.opt("is_error") as? Boolean
                previewOutcome
                    ?: if (truncated) {
                        if (explicitError == true) NativeToolOutcome.Failed else NativeToolOutcome.Completed
                    } else {
                        classifyNativeToolOutcome(
                            resolvedToolName.orEmpty(),
                            source as? JSONObject ?: content,
                            explicitError,
                        )
                    }
            } else {
                null
            }
        out.add(
            SessionMessage(
                role = role,
                content = if (role == "user" && historyAttachments.names.isNotEmpty()) officeUploadCaption(content) else content,
                timestamp = o.str("timestamp").ifBlank { null },
                displayKind = kind,
                messageUid = o.nativeText("message_uid").takeIf { it.isNotBlank() && it.length <= 256 },
                replyTo = if (role == "user") o.recoverableHistoryReply() else null,
                toolName = resolvedToolName,
                toolDevices = if (toolRequest) o.historyToolDevices(fromPreview) else emptyMap(),
                writeCalls =
                    if (toolRequest &&
                        !fromPreview &&
                        !truncated &&
                        display == null &&
                        kind != "internal_notification" &&
                        notice == null
                    ) {
                        o.historyWriteProofs(rowId)
                    } else {
                        emptyMap()
                    },
                toolDevice =
                    if (role == "tool") {
                        o.toolDevice(resolvedToolName.orEmpty(), fromPreview)
                    } else {
                        null
                    },
                toolCallId = o.str("tool_call_id").ifBlank { null },
                toolFailed = toolOutcome?.countsAsFailed,
                toolStatus = toolOutcome?.wireStatus,
                // 服务端消息 id：merge/去重的唯一可靠标识（P1-3）
                serverId = rowId,
                orderedParts = bodyParts,
                structuredSearchText = sessionSearchWireText(visible),
                delegationNotice = o.historyDelegationNotice(role, kind, content),
                reasoning =
                    if (role == "assistant") {
                        o.nativeText("reasoning_content").ifBlank { o.nativeText("reasoning") }
                    } else {
                        ""
                    },
                truncated = truncated,
                attachmentNames =
                    if (album !=
                        null
                    ) {
                        historyAttachments.names.map(::officeAttachmentLabel) + (preview?.photos?.map { it.name } ?: album.labels)
                    } else {
                        historyAttachments.names.map(::officeAttachmentLabel)
                    },
                photoPreview = preview,
                inputFilesDigest =
                    if (truncated && steer) {
                        null
                    } else if (photoSteer != null) {
                        photoSteer.steerFilesDigest
                    } else if (storedSteer) {
                        o.nativeText("mo_steer_files_digest").verifiedSteerDigest()
                    } else if (role == "user" && display == null && (album != null || historyAttachments.names.isNotEmpty())) {
                        val files = buildList { scanLeadingAtFileLines(content) { add(it) } }
                        inputFilesDigest(files, album?.images.orEmpty())
                    } else {
                        null
                    },
                attachmentIds = historyAttachments.ids,
                hasHiddenOriginalAttachments =
                    album != null ||
                        omittedImages ||
                        maskedSteer != null ||
                        storedSteer ||
                        historyAttachments.hasHiddenOriginalAttachments,
                reactions = parseMessageReactions(o.optJSONArray("reactions")).map { it.toMessageReaction() },
            ),
        )
    }
    return out
}

private val historyMultimodalAttachmentTypes =
    setOf(
        "image",
        "image_url",
        "input_image",
        "file",
        "input_file",
        "document",
        "audio",
        "input_audio",
        "attachment",
        "video",
    )

private data class HistoryAttachmentMetadata(
    val names: List<String> = emptyList(),
    val ids: List<String> = emptyList(),
    val hasHiddenOriginalAttachments: Boolean = false,
)

private fun normalizeAttachmentBasename(raw: String): String {
    val trimmed =
        raw
            .removePrefix("@file:")
            .trim()
            .trim('`', '"', '\'')
    return trimmed
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .trim()
        .lowercase()
}

private fun extractHistoryAttachmentMetadata(
    raw: JSONObject,
    visible: JSONObject,
): HistoryAttachmentMetadata {
    // Keep names and IDs strictly 1:1 positionally aligned; an entry without an ID gets "".
    // Preserve exact multiplicity of ID-less entries within any single source array, while avoiding
    // artificial double-counting when identical entries are mirrored across separate metadata fields.
    val visibleEntries = ArrayList<Pair<String, String>>()
    val visibleSeenIds = HashSet<String>()
    val visibleEmittedByName = HashMap<String, Int>()
    var visibleCount = 0

    fun appendEntryInto(
        name: String,
        id: String,
        targetEntries: MutableList<Pair<String, String>>,
        seenIds: MutableSet<String>,
        emittedByName: MutableMap<String, Int>,
        sourceByName: MutableMap<String, Int>,
        onCount: () -> Unit,
    ) {
        val cleanName = name.trim()
        val cleanId = id.trim()
        val effectiveName = cleanName.ifEmpty { cleanId }
        if (effectiveName.isEmpty()) return
        val sourceCount = (sourceByName[effectiveName] ?: 0) + 1
        sourceByName[effectiveName] = sourceCount
        if (cleanId.isNotEmpty()) {
            if (seenIds.add(cleanId)) {
                targetEntries.add(effectiveName to cleanId)
                emittedByName[effectiveName] = maxOf(emittedByName[effectiveName] ?: 0, sourceCount)
                onCount()
            }
            return
        }
        val emitted = emittedByName[effectiveName] ?: 0
        if (sourceCount > emitted) {
            targetEntries.add(effectiveName to "")
            emittedByName[effectiveName] = sourceCount
            onCount()
        }
    }

    fun recordEntryInto(
        entry: Any?,
        targetEntries: MutableList<Pair<String, String>>,
        seenIds: MutableSet<String>,
        emittedByName: MutableMap<String, Int>,
        sourceByName: MutableMap<String, Int>,
        onCount: () -> Unit,
    ) {
        when (entry) {
            is String -> {
                val clean = entry.trim()
                if (clean.isNotEmpty()) {
                    appendEntryInto(clean, "", targetEntries, seenIds, emittedByName, sourceByName, onCount)
                }
            }
            is JSONObject -> {
                val id =
                    entry
                        .clean("attachment_id")
                        .ifBlank { entry.clean("upload_id") }
                        .ifBlank { entry.clean("file_id") }
                        .ifBlank { entry.clean("id") }
                val nestedFile = entry.optJSONObject("file")
                val name =
                    entry
                        .clean("filename")
                        .ifBlank { entry.clean("name") }
                        .ifBlank { entry.clean("title") }
                        .ifBlank { nestedFile?.clean("filename").orEmpty() }
                        .ifBlank { nestedFile?.clean("name").orEmpty() }
                appendEntryInto(name, id, targetEntries, seenIds, emittedByName, sourceByName, onCount)
            }
        }
    }

    fun scanAttachmentArrayInto(
        arr: JSONArray?,
        targetEntries: MutableList<Pair<String, String>>,
        seenIds: MutableSet<String>,
        emittedByName: MutableMap<String, Int>,
        onCount: () -> Unit,
    ) {
        if (arr == null) return
        val sourceByName = HashMap<String, Int>()
        for (i in 0 until arr.length()) {
            recordEntryInto(arr.opt(i), targetEntries, seenIds, emittedByName, sourceByName, onCount)
        }
    }

    fun scanContentBlocksInto(
        arr: JSONArray?,
        targetEntries: MutableList<Pair<String, String>>,
        seenIds: MutableSet<String>,
        emittedByName: MutableMap<String, Int>,
        onCount: () -> Unit,
    ) {
        if (arr == null) return
        val sourceByName = HashMap<String, Int>()
        for (i in 0 until arr.length()) {
            val block = arr.optJSONObject(i) ?: continue
            val type = block.clean("type").lowercase()
            val hasAttachmentPayload =
                type in historyMultimodalAttachmentTypes ||
                    block.has("image_url") ||
                    block.has("file") ||
                    block.has("attachment_id") ||
                    block.has("upload_id")
            if (!hasAttachmentPayload) continue
            val beforeCount = targetEntries.size
            recordEntryInto(block, targetEntries, seenIds, emittedByName, sourceByName, onCount)
            if (targetEntries.size == beforeCount) {
                appendEntryInto(
                    "[${type.ifBlank { "attachment" }}:${i + 1}]",
                    "",
                    targetEntries,
                    seenIds,
                    emittedByName,
                    sourceByName,
                    onCount,
                )
            }
        }
    }

    fun alignedIds(entries: List<Pair<String, String>>): List<String> =
        if (entries.any { it.second.isNotEmpty() }) entries.map { it.second } else emptyList()

    val hasDisplayProjection = visible !== raw
    if (hasDisplayProjection) {
        // When Hermes supplies display_content, build user-visible attachments strictly from the display projection.
        scanAttachmentArrayInto(
            raw.optJSONObject("display_metadata")?.optJSONArray("attachments"),
            visibleEntries,
            visibleSeenIds,
            visibleEmittedByName,
        ) { visibleCount++ }
        scanContentBlocksInto(
            visible.optJSONArray("content"),
            visibleEntries,
            visibleSeenIds,
            visibleEmittedByName,
        ) { visibleCount++ }
        val visibleAtSourceByName = HashMap<String, Int>()
        scanLeadingAtFileLines(messageContent(visible)) { token ->
            appendEntryInto(
                token,
                "",
                visibleEntries,
                visibleSeenIds,
                visibleEmittedByName,
                visibleAtSourceByName,
            ) { visibleCount++ }
        }
        val rawEntries = ArrayList<Pair<String, String>>()
        val rawSeenIds = HashSet<String>()
        val rawEmittedByName = HashMap<String, Int>()
        var rawCount = 0
        scanAttachmentArrayInto(raw.optJSONArray("attachments"), rawEntries, rawSeenIds, rawEmittedByName) { rawCount++ }
        scanAttachmentArrayInto(
            raw.optJSONObject("metadata")?.optJSONArray("attachments"),
            rawEntries,
            rawSeenIds,
            rawEmittedByName,
        ) { rawCount++ }
        scanAttachmentArrayInto(
            raw.optJSONObject("meta")?.optJSONArray("attachments"),
            rawEntries,
            rawSeenIds,
            rawEmittedByName,
        ) { rawCount++ }
        scanContentBlocksInto(raw.optJSONArray("content"), rawEntries, rawSeenIds, rawEmittedByName) { rawCount++ }
        val rawAtSourceByName = HashMap<String, Int>()
        scanLeadingAtFileLines(messageContent(raw)) { token ->
            appendEntryInto(
                token,
                "",
                rawEntries,
                rawSeenIds,
                rawEmittedByName,
                rawAtSourceByName,
            ) { rawCount++ }
        }
        val visibleNames = visibleEntries.map { it.first }
        val visibleNonBlankIds = visibleEntries.mapNotNull { it.second.takeIf(String::isNotEmpty) }.toSet()
        val visibleNameCounts = visibleNames.groupingBy { it }.eachCount()
        val visibleBasenameCounts =
            visibleNames
                .map(::normalizeAttachmentBasename)
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()
        val rawNameCounts = rawEntries.map { it.first }.groupingBy { it }.eachCount()
        val rawBasenameCounts =
            rawEntries
                .map { normalizeAttachmentBasename(it.first) }
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()
        val hasUnrepresentedRawId =
            rawEntries.any { (_, rawId) -> rawId.isNotEmpty() && rawId !in visibleNonBlankIds }
        val hasUnrepresentedRawName =
            rawNameCounts.any { (rawName, count) ->
                val base = normalizeAttachmentBasename(rawName)
                val exactMatch = (visibleNameCounts[rawName] ?: 0) >= count
                val baseMatch = base.isNotEmpty() && (visibleBasenameCounts[base] ?: 0) >= (rawBasenameCounts[base] ?: count)
                !exactMatch && !baseMatch
            }
        val hasHidden =
            rawCount > visibleCount ||
                hasUnrepresentedRawId ||
                hasUnrepresentedRawName
        return HistoryAttachmentMetadata(
            names = visibleNames,
            ids = alignedIds(visibleEntries),
            hasHiddenOriginalAttachments = hasHidden,
        )
    }

    scanAttachmentArrayInto(raw.optJSONArray("attachments"), visibleEntries, visibleSeenIds, visibleEmittedByName) { visibleCount++ }
    scanAttachmentArrayInto(
        raw.optJSONObject("display_metadata")?.optJSONArray("attachments"),
        visibleEntries,
        visibleSeenIds,
        visibleEmittedByName,
    ) { visibleCount++ }
    scanAttachmentArrayInto(
        raw.optJSONObject("metadata")?.optJSONArray("attachments"),
        visibleEntries,
        visibleSeenIds,
        visibleEmittedByName,
    ) { visibleCount++ }
    scanAttachmentArrayInto(
        raw.optJSONObject("meta")?.optJSONArray("attachments"),
        visibleEntries,
        visibleSeenIds,
        visibleEmittedByName,
    ) { visibleCount++ }
    scanContentBlocksInto(visible.optJSONArray("content"), visibleEntries, visibleSeenIds, visibleEmittedByName) { visibleCount++ }
    val atSourceByName = HashMap<String, Int>()
    scanLeadingAtFileLines(messageContent(visible)) { token ->
        appendEntryInto(token, "", visibleEntries, visibleSeenIds, visibleEmittedByName, atSourceByName) { visibleCount++ }
    }
    return HistoryAttachmentMetadata(
        names = visibleEntries.map { it.first },
        ids = alignedIds(visibleEntries),
        hasHiddenOriginalAttachments = false,
    )
}

private val leadingAtFileLinePattern =
    Regex("""^[ \t]*@file:(?:`([^`\r\n]+)`|"([^"\r\n]+)"|'([^'\r\n]+)'|([^\s\r\n]+))[ \t]*$""")

private fun scanLeadingAtFileLines(
    text: String,
    onToken: (String) -> Unit,
) {
    if (text.isBlank() || "@file:" !in text) return
    officeSubmission(text)?.let { submission ->
        submission.refs.forEach(onToken)
        return
    }
    val lines = text.split('\n')
    var index = 0
    while (index < lines.size && lines[index].isBlank()) index++
    while (index < lines.size) {
        val line = lines[index].trimEnd('\r')
        val match = leadingAtFileLinePattern.matchEntire(line) ?: break
        val token =
            match.groupValues[1]
                .ifBlank { match.groupValues[2] }
                .ifBlank { match.groupValues[3] }
                .ifBlank { match.groupValues[4] }
                .trim()
        if (token.isNotEmpty()) onToken("@file:$token")
        index++
    }
}

/** Message bodies may contain the literal string "null". Only a missing field or JSON null is absent. */
internal fun JSONObject.messageBodyField(key: String): String = if (isNull(key)) "" else optString(key, "")

private fun JSONObject.messageBlockText(): String = messageBodyField("text").ifBlank { messageBodyField("content") }

/** content 一般是字符串；兼容 [{type:"text",text:"..."}] 结构 */
internal fun messageContent(o: JSONObject): String {
    if (!o.has("content") || o.isNull("content")) return o.nativeText("text").ifEmpty { o.messageBodyField("output") }
    return when (val raw = o.opt("content")) {
        is String -> raw
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until raw.length()) {
                val item = raw.optJSONObject(i)
                if (item == null) continue
                val t = item.messageBlockText()
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(t)
                }
            }
            sb.toString()
        }
        is JSONObject -> if (raw.has("text") || raw.has("content")) raw.messageBlockText() else raw.toString()
        else -> o.messageBodyField("content")
    }
}

internal fun displayKind(o: JSONObject): String? {
    val direct = o.str("display_kind").ifBlank { o.str("displayKind") }
    if (direct.isNotBlank()) return direct
    val meta = o.optJSONObject("metadata") ?: o.optJSONObject("meta") ?: return null
    return meta.str("display_kind").ifBlank { null }
}

/** 数字或数字字符串都能读；缺失/非法返回 null（消息 id 用） */
internal fun JSONObject.longOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    val n = optLong(key, Long.MIN_VALUE)
    if (n != Long.MIN_VALUE) return n
    return str(key).trim().toLongOrNull()
}
