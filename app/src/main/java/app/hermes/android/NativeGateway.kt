package app.hermes.android

import app.hermes.android.gateway.DurableLocalCalendarIdempotencyLedger
import app.hermes.android.gateway.LocalCalendarConfirmationHub
import app.hermes.android.gateway.LocalCalendarOwnership
import app.hermes.android.gateway.LocalCalendarResponse
import app.hermes.android.gateway.PhoneCalendarTaskHandler
import app.hermes.android.gateway.SharedPrefsLocalCalendarReceiptStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val GATEWAY_PROTOCOL = "hermes-gateway-v1"
internal const val BILLING_STEP_UP_TIMEOUT_MS: Long = 300_000L
private const val TICKET_PROTOCOL_PREFIX = "hermes-gateway-ticket."
internal const val WS_PROTOCOL_HEADER = "Sec-WebSocket-Protocol"
private const val MAX_TICKET_BYTES = 4096L
private val ticketFormat = Regex("[a-zA-Z0-9_-]+")

// A management page can reach only the login that issued its client. Never a newer one.
private val issuedManagementClients = java.util.WeakHashMap<AgentDistributionClient, NativeGateway>()

internal fun AgentDistributionClient.issuingGateway(): NativeGateway? =
    synchronized(issuedManagementClients) { issuedManagementClients[this] }

// Only documented machine reasons cross the boundary; diagnostics can echo request data.

private class GatewayFamily(
    transport: OkHttpClient,
    val accountIdentity: () -> String?,
    val phone: PhoneAccess?,
    val services: (() -> ServiceAvailability)?,
    val accountActiveSnapshot: () -> Boolean = { true },
    val termuxEndpoint: TermuxEndpointValidation.Accepted? = null,
) {
    // Preserve the host's TLS/DNS configuration, without inheriting HTTP credentials or header loggers.
    val upgradeClient =
        transport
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
            .build()
    var deviceContext: android.content.Context? = null
    val stoppedPhoneWork =
        StoppedPhoneWork { deviceContext?.getSharedPreferences(STOPPED_PHONE_WORK, android.content.Context.MODE_PRIVATE) }
    var storage: AccountStorageScope? = null

    @Volatile var phoneAccessActive = false

    @Volatile var generation = 0L
    var connectionGeneration = 0L
    val activeChatConnections = MutableStateFlow<Map<String, Long>>(emptyMap())
    var directory: NativeProfileDirectory? = null

    // A roster can revoke access independently of the subsequent active-profile lookup.
    var observedProfiles: Set<String>? = null

    // Updated only after the full local teardown succeeds, so a storage failure remains retryable.
    var cleanedRoster: Pair<String, Set<String>>? = null
    val restrictions = mutableSetOf<(Set<String>) -> Unit>()
    val phoneGrants = PhoneProfileGrants()
    val discovery = Mutex()

    // Issued and published under discovery. Slow management reads run outside the
    // mutex and must not narrow a newer, already verified directory.
    var rosterSerial = 0L
    var publishedRoster = 0L
    val foregroundReads = SharedReads<NativeProfileDirectory>(limitsRequests = false)
    lateinit var primary: NativeGateway
    val routes = mutableMapOf<String, NativeGateway>()
}

/** Callers share sockets only inside the same authenticated profile. */
internal class NativeGateway private constructor(
    private val base: HttpUrl,
    private val client: OkHttpClient,
    private val openTimeoutMillis: Long,
    private val rpcTimeoutMillis: Long,
    private val family: GatewayFamily,
    internal val routeProfile: String?,
) {
    constructor(
        base: HttpUrl,
        client: OkHttpClient,
        openTimeoutMillis: Long = 15_000L,
        rpcTimeoutMillis: Long = 45_000L,
        socketTransport: OkHttpClient = client,
        phone: PhoneAccess? = null,
        services: (() -> ServiceAvailability)? = null,
        accountActiveSnapshot: () -> Boolean = { true },
        accountIdentity: () -> String?,
    ) : this(
        base,
        client,
        openTimeoutMillis,
        rpcTimeoutMillis,
        GatewayFamily(socketTransport, accountIdentity, phone, services, accountActiveSnapshot),
        null,
    )

    init {
        val termux = family.termuxEndpoint
        if (termux == null) {
            require(base.isHttps && base.encodedPath == "/" && base.query == null && base.fragment == null)
        } else {
            require(termux.requiresEndpointAuth && termux.origin == base)
        }
        require(base.username.isEmpty() && base.password.isEmpty())
        if (routeProfile == null) family.primary = this
    }

    internal companion object {
        fun forCompanionTermux(
            endpoint: TermuxEndpointValidation.Accepted,
            client: OkHttpClient,
            openTimeoutMillis: Long = 15_000L,
            rpcTimeoutMillis: Long = 45_000L,
            socketTransport: OkHttpClient = client,
            services: (() -> ServiceAvailability)? = null,
            accountActiveSnapshot: () -> Boolean = { true },
            accountIdentity: () -> String?,
        ): NativeGateway =
            NativeGateway(
                base = endpoint.origin,
                client = client,
                openTimeoutMillis = openTimeoutMillis,
                rpcTimeoutMillis = rpcTimeoutMillis,
                family =
                    GatewayFamily(
                        transport = companionTermuxTransport(socketTransport),
                        accountIdentity = accountIdentity,
                        phone = null,
                        services = services,
                        accountActiveSnapshot = accountActiveSnapshot,
                        termuxEndpoint = endpoint,
                    ),
                routeProfile = null,
            )
    }

    private val ticketUrl = requireNotNull(base.resolve("/api/auth/ws-ticket"))
    private val socketUrl = requireNotNull(base.resolve("/api/ws"))
    private val poolLock = family
    private val poolScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelConnection = MutableStateFlow(0L)
    internal val modelConnectionGeneration: StateFlow<Long> get() = modelConnection
    private var pooled: SocketSlot? = null
        set(value) {
            field = value
            modelConnection.value = value?.connection?.connectionGeneration ?: 0L
        }
    private val liveAudio = mutableSetOf<NativeVoiceSocket>()
    private val requestLookups = mutableSetOf<NativeGatewaySocket>()
    private var reverseRequests = NativeGatewayReverseRequests()
    private var replayEpochs = NativeGatewayReplayEpochs()
    private val mutableDirectoryChanges =
        MutableSharedFlow<DirectoryHint>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val directoryChanges: SharedFlow<DirectoryHint> = mutableDirectoryChanges.asSharedFlow()
    private val mutableModelCatalogChanges =
        MutableSharedFlow<Long?>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    // Subscribe before the first read. A null generation requests this picker's initial snapshot.
    val modelCatalogChanges: Flow<Long?> =
        mutableModelCatalogChanges
            .onSubscription { emit(null) }
            .onCompletion {
                synchronized(poolLock) { pooled?.connection }?.let(::retireIfUnused)
            }
    private val mutableGroupChanges =
        MutableSharedFlow<GroupChangeHint>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val groupChanges: SharedFlow<GroupChangeHint> = mutableGroupChanges.asSharedFlow()
    private val mutableBtwEvents =
        MutableSharedFlow<BtwCompleteSignal>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val btwEvents: SharedFlow<BtwCompleteSignal> = mutableBtwEvents.asSharedFlow()
    private val mutableBackgroundEvents =
        MutableSharedFlow<BackgroundCompleteSignal>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val backgroundEvents: SharedFlow<BackgroundCompleteSignal> = mutableBackgroundEvents.asSharedFlow()
    private val mutableMoaEvents =
        MutableSharedFlow<MoaEventSignal>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val moaEvents: SharedFlow<MoaEventSignal> = mutableMoaEvents.asSharedFlow()
    private val mutableReactionEvents =
        MutableSharedFlow<MessageReactionSignal>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val reactionEvents: SharedFlow<MessageReactionSignal> = mutableReactionEvents.asSharedFlow()
    internal val origin: HttpUrl get() = base
    internal val currentConnectionGeneration: Long
        get() = synchronized(poolLock) { pooled?.connection?.connectionGeneration ?: 0L }

    /** Only an already attached chat can prove execution. Never open or attach to poll activity. */
    internal fun observesExecution(
        sessionId: String,
        authentication: Long,
    ): Boolean {
        val active = synchronized(poolLock) { if (family.generation == authentication) pooled?.connection else null }
        return active?.executionScope(sessionId) != null
    }

    private val http =
        client
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

    // The directory can recover a stale pooled socket. Ticket issuance is a one-shot POST.
    private val directoryHttp = http.newBuilder().retryOnConnectionFailure(true).build()

    private class SocketSlot(
        val connection: NativeGatewaySocket,
        val dial: Deferred<Unit>,
        var waiting: Int = 0,
    )

    val authenticationGeneration: Long get() = synchronized(poolLock) { family.generation }

    internal fun phoneProfileAccess(profile: String) = family.phoneGrants.capture(profile)

    internal fun bindStorage(storage: AccountStorageScope) {
        synchronized(poolLock) {
            if (family.accountIdentity() == storage.identity && storage.owns(storage.key)) family.storage = storage
        }
    }

    internal val activeChatConnections: StateFlow<Map<String, Long>> get() = family.activeChatConnections

    internal val knownDirectory: NativeProfileDirectory? get() = synchronized(poolLock) { family.directory }

    /** A first directory response may revoke, but cannot add, a grant before /active succeeds.
     * Observers belong to this login and run on the UI thread before the second request. */
    internal fun observeRestrictions(restrict: (Set<String>) -> Unit): () -> Unit {
        val known =
            synchronized(poolLock) {
                family.restrictions.add(restrict)
                family.observedProfiles
            }
        known?.let(restrict)
        return { synchronized(poolLock) { family.restrictions.remove(restrict) } }
    }

    internal val currentProfile: String?
        get() = synchronized(poolLock) { family.directory?.let { it.defaultProfile.takeIf(it.profiles::contains) } }

    fun withProfile(profile: String): NativeGateway {
        require(nativeProfileName.matches(profile))
        return synchronized(poolLock) {
            family.routes.getOrPut(profile) { NativeGateway(base, client, openTimeoutMillis, rpcTimeoutMillis, family, profile) }
        }
    }

    fun invalidateAuthentication() {
        val audio = mutableListOf<NativeVoiceSocket>()
        val lookups = mutableListOf<NativeGatewaySocket>()
        val revoked =
            synchronized(poolLock) {
                family.generation++
                family.phoneGrants.reset()
                family.directory = null
                family.observedProfiles = null
                family.cleanedRoster = null
                family.restrictions.clear()
                family.storage = null
                family.activeChatConnections.value = emptyMap()
                (listOf(family.primary) + family.routes.values).mapNotNull { gateway ->
                    audio.addAll(gateway.liveAudio)
                    gateway.liveAudio.clear()
                    lookups.addAll(gateway.requestLookups)
                    gateway.requestLookups.clear()
                    gateway.reverseRequests = NativeGatewayReverseRequests()
                    gateway.replayEpochs = NativeGatewayReplayEpochs()
                    gateway.pooled.also { gateway.pooled = null }
                }
            }
        audio.forEach { it.revoke() }
        lookups.forEach { it.revoke() }
        revoked.forEach { slot ->
            slot.connection.revoke()
            slot.dial.cancel()
        }
    }

    internal fun installPhoneAccess(
        context: android.content.Context,
        active: Boolean = false,
    ) {
        family.deviceContext = context
        family.phoneAccessActive = active
    }

    internal fun activatePhoneAccess(active: Boolean) {
        family.phoneAccessActive = active
        if (!active) {
            family.phoneGrants.reset()
            val sockets = synchronized(poolLock) { family.routes.values.mapNotNull { it.pooled?.connection } }
            sockets.forEach {
                it.withdrawReading()
                it.revokeAndWithdrawPhoneAccess()
            }
        }
    }

    /** Presence can use only a connection already opened for this authenticated Bot. */
    internal fun readingSocket(
        reader: MobileReader,
        auth: Long,
    ): NativeGatewaySocket? {
        if (!family.phoneAccessActive || family.accountIdentity() != reader.account) return null
        return synchronized(poolLock) {
            if (family.generation != auth || reader.profile !in family.directory?.profiles.orEmpty()) return null
            val slot = family.routes[reader.profile]?.pooled ?: return null
            slot.connection.takeIf {
                slot.dial.isCompleted && !it.isClosed && reader.matches(it.accountIdentity, it.profile)
            }
        }
    }

    internal suspend fun updatePhoneAccess(profile: String): GuideRouteStatus {
        val target = withProfile(profile)
        val handle = target.open(receivePrompts = false)
        return try {
            val current = synchronized(poolLock) { target.pooled?.connection }
            current?.syncPhoneAccess(probe = true) ?: GuideRouteStatus.Offline
        } finally {
            handle.close()
        }
    }

    internal suspend fun refreshConnectedPhone(profile: String) {
        val socket = synchronized(poolLock) { family.routes[profile]?.pooled?.connection } ?: return
        if (!socket.isClosed) socket.syncPhoneAccess()
    }

    internal fun forgetPhoneAccess(profile: String) {
        val current = synchronized(poolLock) { family.routes[profile]?.pooled?.connection }
        current?.revokeAndWithdrawPhoneAccess()
    }

    /** Offline stops are valid even without a socket. The account checkpoint
     * may still need a pending row to bind a lost submit receipt. */
    internal fun stopPhoneWork(
        identity: String,
        target: StopRecord,
    ): Boolean {
        if (identity.isBlank() || family.accountIdentity() != identity || routeProfile != null && routeProfile != target.profile) {
            return false
        }
        val stored = family.stoppedPhoneWork.block(identity, target)
        val current = synchronized(poolLock) { family.routes[target.profile]?.pooled?.connection }
        if (current?.accountIdentity == identity) current.cancelStoppedPhoneWork(target)
        return stored
    }

    suspend fun open(
        expectedAuthentication: Long = authenticationGeneration,
        receivePrompts: Boolean = true,
        allowBranch: Boolean = false,
        allowSessionControl: Boolean = false,
        reconnect: NativeReplayCursor? = null,
    ): NativeGatewayConnection = openScoped(expectedAuthentication, receivePrompts, allowBranch, null, allowSessionControl, reconnect)

    private suspend fun openScoped(
        expectedAuthentication: Long,
        receivePrompts: Boolean,
        allowBranch: Boolean,
        workspace: NativeWorkspaceAccess?,
        allowSessionControl: Boolean = false,
        reconnect: NativeReplayCursor? = null,
    ): NativeGatewayConnection {
        val gateway =
            if (routeProfile == null) {
                val directory =
                    synchronized(poolLock) {
                        family.directory?.takeIf { it.defaultProfile in it.profiles }
                    } ?: profileDirectory()
                withProfile(directory.defaultProfile)
            } else {
                this
            }
        return gateway.openPooled(expectedAuthentication, receivePrompts, allowBranch, workspace, allowSessionControl, reconnect)
    }

    private suspend fun openPooled(
        expectedAuthentication: Long,
        receivePrompts: Boolean,
        allowBranch: Boolean,
        workspace: NativeWorkspaceAccess?,
        allowSessionControl: Boolean = false,
        reconnect: NativeReplayCursor? = null,
    ): NativeGatewayConnection {
        val context = currentCoroutineContext()
        // The auth lock can revoke the pool. Read its identity before taking the pool lock and fence it by generation below.
        val account = family.accountIdentity() ?: throw ApiException("请先登录 Hermes", httpCode = 401)
        val slot =
            synchronized(poolLock) {
                context.ensureActive()
                requireAuthentication(expectedAuthentication)
                val current = pooled?.takeUnless { it.connection.isClosed } ?: newSocketSlot(account).also { pooled = it }
                if (receivePrompts && workspace == null && reconnect != null && !current.dial.isCompleted) {
                    current.connection.hello.offer(reconnect) { context[kotlinx.coroutines.Job]?.isActive == true }
                }
                current.waiting++
                current
            }
        try {
            slot.dial.await()
            if (workspace == null && family.deviceContext != null) slot.connection.syncPhoneAccess()
            context.ensureActive()
            val handle = slot.connection.acquire(receivePrompts, allowBranch, workspace, allowSessionControl)
            try {
                synchronized(poolLock) {
                    context.ensureActive()
                    requireAuthentication(expectedAuthentication)
                    // An optional read opens a short-lived socket too. Publishing that socket here
                    // would cause the capability probe to repeatedly invalidate its own result.
                    if (receivePrompts && workspace == null && pooled === slot) {
                        val bot = checkNotNull(routeProfile)
                        val generations = family.activeChatConnections.value
                        val next = slot.connection.connectionGeneration
                        if (generations[bot] != next) family.activeChatConnections.value = generations + (bot to next)
                    }
                }
                return handle
            } catch (failure: Exception) {
                handle.close()
                throw failure
            }
        } finally {
            synchronized(poolLock) { slot.waiting-- }
            retireIfUnused(slot.connection)
        }
    }

    private fun requireAuthentication(expected: Long) {
        if (expected != family.generation) throw nativeAuthenticationChanged()
        val profiles = family.directory?.profiles ?: family.observedProfiles
        if (routeProfile != null && profiles != null && routeProfile !in profiles) {
            throw NativeGatewayRpcException(4003, "profile_not_found")
        }
    }

    suspend fun profileDirectory(): NativeProfileDirectory = readDirectory(automatic = false)

    internal suspend fun foregroundDirectory(): NativeProfileDirectory {
        val services = family.services?.invoke() ?: return readDirectory(automatic = true)
        val generation = authenticationGeneration
        val directory =
            services.checks.foregroundDirectory(family.foregroundReads) {
                if (family.services?.invoke() !== services || generation != authenticationGeneration) throw nativeAuthenticationChanged()
                readDirectory(automatic = true)
            }
        if (family.services?.invoke() !== services || generation != authenticationGeneration) throw nativeAuthenticationChanged()
        return directory
    }

    internal fun mayRefreshProfile(
        profile: String,
        method: String,
    ): Boolean {
        val services = family.services?.invoke() ?: return true
        return services.gatewayReads(profile).all { services.mayRead(it) } && services.mayRead(services.rpc(method, profile))
    }

    private suspend fun readDirectory(automatic: Boolean): NativeProfileDirectory {
        val generation = authenticationGeneration
        val services = family.services?.invoke()
        return family.discovery.withLock {
            synchronized(poolLock) { requireAuthentication(generation) }
            val owner = family.accountIdentity()
            try {
                fetchDirectory(generation, owner, services, automatic)
            } catch (failure: ApiException) {
                // Only a denial from the directory itself revokes every Bot. A session
                // denial or a temporary transport failure has a narrower scope.
                if (failure.httpCode in setOf(401, 403)) {
                    // A reminder refresh can be the only reader of a deny response. Apply it
                    // here as well, before any foreground page can reuse a cached route.
                    try {
                        family.primary.restrictRoutes(generation, emptyList(), owner)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (cleanup: Exception) {
                        // Keep the original denial visible even when device storage fails.
                        failure.addSuppressed(cleanup)
                    }
                }
                throw failure
            }
        }
    }

    private fun checkRosterSlot(
        generation: Long,
        owner: String,
        account: String,
    ) {
        if (family.accountIdentity() != owner) throw nativeAuthenticationChanged()
        synchronized(poolLock) {
            requireAuthentication(generation)
            val storage = family.storage
            if (storage?.key != account || storage.identity != owner) throw nativeAuthenticationChanged()
        }
    }

    /** Bind all management reads, including distribution maintenance, to this login.
     * A management snapshot cannot add grants. That takes /profiles/active as well. */
    internal fun agentDistributionClient(): AgentDistributionClient {
        val generation = authenticationGeneration
        val source = synchronized(poolLock) { family.storage } ?: throw nativeAuthenticationChanged()

        fun verify() = checkRosterSlot(generation, source.identity, source.key)
        verify()
        val reader = managementRoster(generation, source.identity, source.key)
        return AgentDistributionClient(base, client, reader, ::verify).also {
            synchronized(issuedManagementClients) { issuedManagementClients[it] = this }
        }
    }

    private fun managementRoster(
        generation: Long,
        owner: String,
        account: String,
        alreadyLocked: Boolean = false,
    ) = AgentRosterReader { fetch, verifyCaller ->
        fun verifySlot() = checkRosterSlot(generation, owner, account)

        fun issue(): Long {
            verifySlot()
            return ++family.rosterSerial
        }
        val serial = if (alreadyLocked) issue() else family.discovery.withLock { issue() }
        val roster = fetch()

        suspend fun publish() {
            verifySlot()
            if (serial <= family.publishedRoster) throw BotProfileProblem("Bot 名单已变化，请重新核对。")
            val previous = synchronized(poolLock) { family.observedProfiles }
            val names = roster.profiles.map { it.name }.filter { previous == null || it in previous }
            // Check the page before applying its own removal. If the page grant
            // expired independently, the account still needs the valid restriction.
            try {
                verifyCaller()
            } finally {
                verifySlot()
                family.primary.restrictRoutes(generation, names, owner, serial)
            }
        }
        // Identity commits hold discovery around the compare, write and read-back.
        // Never acquire that non-reentrant mutex again from inside the transaction.
        if (alreadyLocked) publish() else family.discovery.withLock { publish() }
        currentCoroutineContext().ensureActive()
        verifySlot()
        roster
    }

    /** Serialize a reviewed identity change with roster observations. A second reader must
     * not restore a removed grant between the final comparison and our receipt. */
    internal suspend fun commitBotIdentityChange(
        client: AgentDistributionClient,
        plan: ReviewedBotChange,
        allowed: DeliveryPermission,
    ): BotChangeReceipt =
        family.discovery.withLock {
            val generation = plan.owner.authentication
            val site = base.toString().trimEnd('/')
            val owner = family.accountIdentity() ?: throw nativeAuthenticationChanged()
            val app = family.deviceContext ?: throw BotProfileProblem("无法核对手机授权，请重新打开此账号")

            fun verifySlot() = checkRosterSlot(generation, owner, plan.owner.account)

            fun requireOriginal() {
                verifySlot()
                if (plan.owner.peerRevision != null ||
                    site != plan.owner.server.trimEnd('/') ||
                    site != client.serverLabel ||
                    plan.id !in knownDirectory?.profiles.orEmpty() ||
                    !allowed()
                ) {
                    throw BotProfileProblem(CHANGED_ROUTE_OWNER)
                }
            }
            check(plan.retiresIdentity)
            requireOriginal()
            val artifacts = ProfileArtifacts(app, plan.owner.account, site)
            val submission = BotIdentitySubmission(plan)
            var stopping = false
            var held: ArtifactReview? = null
            var refused = false
            var stillHeld = false
            val receipt =
                try {
                    val reader = managementRoster(generation, owner, plan.owner.account, alreadyLocked = true)
                    val guarded =
                        client
                            .guarded {
                                verifySlot()
                                allowed()
                            }.observing(reader)
                    guarded
                        .applyReviewedBotChange(plan, submission) {
                            if (artifacts.pending(plan.id)) throw BotProfileProblem("上次更改待核，请先核对服务器和 Bot 名单。")
                            currentCoroutineContext().ensureActive()
                            requireOriginal()
                            stopping = true
                            family.phoneGrants.restrict(knownDirectory?.profiles.orEmpty() - plan.id)
                            withContext(NonCancellable + Dispatchers.IO) {
                                try {
                                    app.retireMobileProfiles(
                                        MobileProfileExit(site, owner) { it == plan.id },
                                        removedProfiles = listOf(plan.id),
                                    )
                                } finally {
                                    PhoneFolders(app).revokeProfile(owner, plan.id)
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            requireOriginal()
                            withContext(NonCancellable + Dispatchers.IO) {
                                held = artifacts.beginReview(plan.id) ?: throw BotProfileProblem("请检查手机存储，再核对 Bot 名单。")
                            }
                            currentCoroutineContext().ensureActive()
                            requireOriginal()
                        }.let { it.copy(message = "${it.message} 原 ID 的本机授权已停用，请另行核对远端设备登记。") }
                } catch (failure: Exception) {
                    if (failure is CancellationException || !stopping) throw failure
                    // Neither a guard exception after a response nor a generic HTTP failure
                    // proves the old identity survived. Never infer that from a name match.
                    refused = submission.outcome == BotIdentityOutcome.Rejected && runCatching { requireOriginal() }.isSuccess
                    when {
                        submission.outcome == BotIdentityOutcome.NotSent ->
                            BotChangeReceipt("未提交。请核对本机权限和文件夹共享。", pending = true)
                        refused -> BotChangeReceipt("更改未执行。原成果保留。本机手机权限已停用，请重新授权。", pending = true)
                        else -> BotChangeReceipt("本机手机权限已停用。更改结果待核，请刷新名单并核对服务器。", pending = true)
                    }
                } finally {
                    if (submission.outcome == BotIdentityOutcome.Accepted) {
                        withContext(NonCancellable) {
                            verifySlot()
                            val current =
                                synchronized(poolLock) {
                                    family.observedProfiles?.toList() ?: family.directory?.profiles.orEmpty()
                                }
                            if (plan.id in current) family.primary.restrictRoutes(generation, current - plan.id, owner)
                        }
                    } else if (submission.outcome == BotIdentityOutcome.NotSent || refused) {
                        held?.let { original ->
                            stillHeld =
                                withContext(NonCancellable + Dispatchers.IO) {
                                    !artifacts.releaseRejected(plan.id, original) && artifacts.pending(plan.id)
                                }
                        }
                    }
                    // No receipt: retain the original bytes and review marker. A later authoritative
                    // omission can retire this owner. Neither a timeout nor a name match can do so.
                }
            if (stillHeld) receipt.copy(message = "${receipt.message} 原成果仍待核。请检查手机存储并核对名单。") else receipt
        }

    private class UnsettledIdentityTarget(
        val artifacts: ProfileArtifacts,
        val review: UnsettledIdentityReview,
        val held: HeldArtifactOwner,
        val verify: () -> Unit,
    )

    /** Same login, same held owner, and a fresh roster that still lists the name. Under the
     * discovery mutex, so no other reader can settle or restore the hold meanwhile. */
    private suspend fun unsettledIdentity(
        client: AgentDistributionClient,
        owner: TaskOwner,
        allowed: DeliveryPermission,
    ): UnsettledIdentityTarget {
        val generation = owner.authentication
        val site = base.toString().trimEnd('/')
        val account = family.accountIdentity() ?: throw nativeAuthenticationChanged()
        val app = family.deviceContext ?: throw BotProfileProblem("无法核对本机记录，请重新打开此账号")

        fun verifySlot() = checkRosterSlot(generation, account, owner.account)

        fun requireOriginal() {
            verifySlot()
            if (owner.peerRevision != null ||
                site != owner.server.trimEnd('/') ||
                site != client.serverLabel ||
                owner.profile !in knownDirectory?.profiles.orEmpty() ||
                !allowed()
            ) {
                throw BotProfileProblem(CHANGED_ROUTE_OWNER)
            }
        }
        requireOriginal()
        val artifacts = ProfileArtifacts(app, owner.account, site)
        val held = artifacts.heldIdentity(owner.profile) ?: throw BotProfileProblem("没有待核的更改。请刷新后再看。")
        val reader = managementRoster(generation, account, owner.account, alreadyLocked = true)
        val roster =
            client
                .guarded {
                    verifySlot()
                    allowed()
                }.observing(reader)
                .listProfiles()
        currentCoroutineContext().ensureActive()
        requireOriginal()
        val latest = artifacts.heldIdentity(owner.profile)
        val review = reviewUnsettledIdentity(owner, roster, latest?.owner, latest?.request)
        if (latest == null || latest.owner != held.owner || latest.request !== held.request) {
            throw BotProfileProblem("待核记录已变化，请重新核对。")
        }
        return UnsettledIdentityTarget(artifacts, review, latest, ::requireOriginal)
    }

    internal suspend fun prepareIdentityContinuation(
        client: AgentDistributionClient,
        owner: TaskOwner,
        allowed: DeliveryPermission,
    ): UnsettledIdentityReview = family.discovery.withLock { unsettledIdentity(client, owner, allowed).review }

    /** Never resubmits the unconfirmed change and never modifies server or phone grants. */
    internal suspend fun continueAsNewIdentity(
        client: AgentDistributionClient,
        review: UnsettledIdentityReview,
        allowed: DeliveryPermission,
        io: CoroutineDispatcher = Dispatchers.IO,
    ): BotChangeReceipt =
        family.discovery.withLock {
            val target = unsettledIdentity(client, review.owner, allowed)
            if (target.review != review) throw BotProfileProblem("Bot 名单或待核记录已变化。请重新打开确认页核对。")
            val caller = currentCoroutineContext()
            caller.ensureActive()
            withContext(io) {
                caller.ensureActive()
                val saved =
                    target.artifacts.continueAsNew(review.id, target.held) {
                        caller.ensureActive()
                        target.verify()
                        caller.ensureActive()
                    }
                if (!saved) {
                    caller.ensureActive()
                    val latest = target.artifacts.heldIdentity(review.id)
                    if (latest == null || latest.owner != review.held || latest.request !== review.request) {
                        throw BotProfileProblem("待核记录已变化。请重新打开确认页核对。")
                    }
                    throw BotProfileProblem("未能完成保存。原记录仍待核。请检查手机存储后再试。")
                }
            }
            BotChangeReceipt(
                "已为 @${review.id} 建立新的资料身份，单独保存新成果。前次更改仍无法确认，没有重新提交。" +
                    "原记录保留在本机，不会交给这个 Bot。不修改服务器和手机授权。此前停用的权限不会恢复。",
            )
        }

    private suspend fun fetchDirectory(
        generation: Long,
        owner: String?,
        services: ServiceAvailability?,
        automatic: Boolean,
    ): NativeProfileDirectory {
        suspend fun read(
            path: String,
            limit: Long,
        ): JSONObject {
            val request = Request.Builder().url(requireNotNull(base.resolve(path))).build()
            if (services == null) return dashboardJson(request, limit)
            if (family.services?.invoke() !== services) throw nativeAuthenticationChanged()
            val target = services.rest(path)
            val epoch = services.epochFor(target)
            val result =
                if (automatic) {
                    services.checks.shareDirectory(target) { dashboardJson(request, limit) }
                } else {
                    // An authorization check preceding a write must not join an earlier snapshot.
                    services.requireRead(target, manual = true)
                    dashboardJson(request, limit)
                }
            if (family.services?.invoke() !== services) throw nativeAuthenticationChanged()
            if (services.epochFor(target) != epoch) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
            return result
        }

        val roster = read("/api/profiles", 2_097_152)
        val names = roster.profileNames()
        restrictRoutes(generation, names, owner)
        val active = read("/api/profiles/active", 4096)
        val directory = roster.profileDirectory(active, names)
        synchronized(poolLock) {
            requireAuthentication(generation)
            family.phoneGrants.retain(directory.profiles)
            family.directory = directory
        }
        if (owner != null) {
            family.deviceContext?.let { app ->
                withContext(NonCancellable + Dispatchers.IO) {
                    if (authenticationGeneration == generation && family.accountIdentity() == owner) {
                        MobileReminderRoster(app, owner).record(directory.profiles, complete = true)
                    }
                }
            }
        }
        return directory
    }

    /** Revocation is final at the first authoritative read. A failed, cancelled or
     * malformed second read can delay new grants, but cannot preserve a removed Bot. */
    private suspend fun restrictRoutes(
        generation: Long,
        names: List<String>,
        owner: String?,
        serial: Long? = null,
    ) {
        val allowed = names.toSet()
        val audio = mutableListOf<NativeVoiceSocket>()
        val lookups = mutableListOf<NativeGatewaySocket>()
        val previous: Set<String>
        val source: AccountStorageScope?
        val revoked =
            synchronized(poolLock) {
                requireAuthentication(generation)
                family.publishedRoster = serial ?: ++family.rosterSerial
                previous = family.observedProfiles ?: family.directory
                    ?.profiles
                    .orEmpty()
                    .toSet()
                source = family.storage?.takeIf { it.identity == owner }
                family.observedProfiles = allowed
                family.services?.invoke()?.restrictProfiles(allowed)
                family.phoneGrants.restrict(names)
                family.directory = family.directory?.restrictedTo(allowed)
                family.activeChatConnections.value =
                    family.activeChatConnections.value.filterKeys { it in allowed }
                family.routes.values.filter { it.routeProfile !in allowed }.mapNotNull { route ->
                    audio.addAll(route.liveAudio)
                    route.liveAudio.clear()
                    lookups.addAll(route.requestLookups)
                    route.requestLookups.clear()
                    route.reverseRequests = NativeGatewayReverseRequests()
                    route.replayEpochs = NativeGatewayReplayEpochs()
                    route.pooled.also { route.pooled = null }
                }
            }
        audio.forEach { it.revoke() }
        lookups.forEach { it.revoke() }
        revoked.forEach { slot ->
            slot.connection.revoke()
            slot.dial.cancel()
        }
        if (synchronized(poolLock) { family.restrictions.isNotEmpty() }) {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                val observers =
                    synchronized(poolLock) {
                        if (family.generation == generation) family.restrictions.toList() else emptyList()
                    }
                for (restrict in observers) restrict(allowed)
            }
        }
        if (owner != null) {
            family.deviceContext?.let { app ->
                // The directory mutex prevents a later restore from overtaking this owner-scoped
                // removal, even if the caller leaves the page or switches accounts now.
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        val roster = owner to allowed
                        if (synchronized(poolLock) { family.cleanedRoster != roster }) {
                            // The original storage key may be a recovered account. Never
                            // resolve it again against a later login or a replacement Bot.
                            try {
                                if (source != null) {
                                    val cached = BotProfileCache(app, source.key).directory()?.profiles.orEmpty()
                                    ProfileArtifacts(app, source.key, base.toString()).restrict(allowed, previous + cached)
                                }
                            } finally {
                                try {
                                    app.retireMobileProfiles(
                                        MobileProfileExit(base.toString(), owner) { it !in allowed },
                                        retainedProfiles = names,
                                    )
                                } finally {
                                    PhoneFolders(app).retainProfiles(owner, names)
                                }
                            }
                            synchronized(poolLock) {
                                if (family.generation == generation) family.cleanedRoster = roster
                            }
                        }
                    } finally {
                        MobileReminderRoster(app, owner).record(names, complete = names.isEmpty())
                        // A reminder service can discover the removal while no Activity or
                        // profile store exists. Narrow the matching account's disk view as well.
                        val storage =
                            synchronized(poolLock) {
                                family.storage?.takeIf { it.identity == owner && family.generation == generation }
                            }
                        if (storage != null) {
                            BotProfileCache(app, storage.key).restrictDirectory(allowed)
                            ComposerDraftStore(app, storage).pauseUnauthorizedQueues(allowed)
                            TaskTemplateStore(app, storage.key).retainProfiles(allowed)
                        }
                    }
                }
            }
        }
    }

    /** Apply the phone owner's explicit MCP changes to its own running profile only. */
    internal suspend fun refreshPhoneTools(): JSONObject {
        check(family.phone?.identity != null)
        val handle =
            withProfile("default").openScoped(
                authenticationGeneration,
                false,
                false,
                NativeWorkspaceAccess.PhoneTools,
            )
        return try {
            handle.call("reload.mcp", JSONObject().put("confirm", true)) {
                check(family.phone.identity != null)
            }
        } finally {
            handle.close()
        }
    }

    suspend fun callProfile(
        profile: String,
        method: String,
        params: JSONObject = JSONObject(),
    ): JSONObject = callProfileGuarded(profile, method, params) {}

    internal suspend fun callProfileGuarded(
        profile: String,
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit,
    ): JSONObject {
        beforeSend()
        val copy = boundRpcInput(method, params, profile)
        val access = NativeWorkspaceAccess.Profile(profile)
        if (!access.allows(method, copy)) throw NativeGatewayRpcException(4003, "permission_denied")
        val handle = withProfile(profile).openScoped(authenticationGeneration, false, false, access)
        return try {
            val result = handle.call(method, copy, beforeSend)
            beforeSend()
            if (method == "profiles.list") result.onlyProfile(profile) else result
        } finally {
            handle.close()
        }
    }

    suspend fun callParityTool(
        profile: String,
        method: String,
        params: JSONObject = JSONObject(),
        beforeSend: () -> Unit = {},
    ): JSONObject {
        val copy = boundRpcInput(method, params, profile)
        val access = NativeWorkspaceAccess.ParityTools(profile)
        if (!access.allows(method, copy)) throw NativeGatewayRpcException(4003, "permission_denied")
        val handle = withProfile(profile).openScoped(authenticationGeneration, false, false, access)
        return try {
            handle.call(method, copy, beforeSend)
        } finally {
            handle.close()
        }
    }

    suspend fun callBillingStepUp(
        profile: String,
        onVerification: (BillingStepUpVerification) -> Unit,
        beforeSend: () -> Unit = {},
        timeoutMillis: Long = BILLING_STEP_UP_TIMEOUT_MS,
    ): JSONObject {
        val route = withProfile(profile)
        val expectedAuth = authenticationGeneration
        val expectedAccount = family.accountIdentity() ?: throw nativeAuthenticationChanged()
        val copy = boundRpcInput("billing.step_up", JSONObject(), profile)
        val access = NativeWorkspaceAccess.ParityTools(profile)
        if (!access.allows("billing.step_up", copy)) throw NativeGatewayRpcException(4003, "permission_denied")

        fun verifyOwner() {
            if (authenticationGeneration != expectedAuth || family.accountIdentity() != expectedAccount) {
                throw nativeAuthenticationChanged()
            }
            synchronized(poolLock) { route.requireAuthentication(expectedAuth) }
        }

        verifyOwner()
        // Use a dedicated independent-lifecycle socket so cancelling step-up A never reuses or disrupts chat,
        // and A's late ID-less verification can never hit a retry B opened on a new socket (#1113).
        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis = rpcTimeoutMillis,
                reverseRequests = route.reverseRequests,
                replayEpochs = route.replayEpochs,
                profile = checkNotNull(route.routeProfile),
                accountIdentity = expectedAccount,
                connectionGeneration = synchronized(poolLock) { ++family.connectionGeneration },
                onDevice = family.phone != null,
                services = family.services?.invoke(),
                stoppedPhoneWork = family.stoppedPhoneWork,
                isProbe = true,
            )
        synchronized(poolLock) {
            route.requireAuthentication(expectedAuth)
            route.requestLookups.add(socket)
        }
        val active =
            java.util.concurrent.atomic
                .AtomicBoolean(true)
        return try {
            route.dial(socket, isProbe = true)
            verifyOwner()
            val handle = socket.acquire(receivePrompts = false, allowBranch = false, workspace = access)
            try {
                handle.callBillingStepUp(
                    params = copy,
                    timeoutMillis = timeoutMillis,
                    onVerification = { rawPayload ->
                        if (active.get() &&
                            authenticationGeneration == expectedAuth &&
                            family.accountIdentity() == expectedAccount
                        ) {
                            parseBillingStepUpVerification(rawPayload)?.let(onVerification)
                        }
                    },
                    beforeSend = {
                        verifyOwner()
                        beforeSend()
                    },
                )
            } finally {
                active.set(false)
                handle.close()
            }
        } finally {
            active.set(false)
            socket.close()
            synchronized(poolLock) { route.requestLookups.remove(socket) }
        }
    }

    internal suspend fun <T> withProfileWorkspace(
        profile: String,
        expectedAuthentication: Long = authenticationGeneration,
        block: suspend (NativeGatewayConnection, Long) -> T,
    ): T {
        val route = withProfile(profile)
        val access = NativeWorkspaceAccess.Profile(profile)
        val handle = route.openScoped(expectedAuthentication, false, false, access)
        val connGen = route.currentConnectionGeneration
        return try {
            block(handle, connGen)
        } finally {
            handle.close()
        }
    }

    /** Read the installation and scoped list and, only on the same live
     * socket, allow one explicit resume of the reviewed paused draft. */
    internal suspend fun withPausedCron(
        profile: String,
        resumeId: String?,
        block: suspend (PausedCronConnection) -> Unit,
    ) {
        val access = NativeWorkspaceAccess.PausedCron(profile, resumeId)
        val handle = withProfile(profile).openScoped(authenticationGeneration, false, false, access)
        try {
            if (handle.contract != NativeChatContract.SessionAuthority) throw NativeGatewayRpcException(-32601, "method_not_found")
            val connection =
                object : PausedCronConnection {
                    private var issued = false

                    override suspend fun profiles() = handle.call("profiles.list", JSONObject().put("include_sessions", false))

                    override suspend fun jobs() =
                        handle.call("cron.manage", JSONObject().put("action", "list").put("include_disabled", true))

                    override suspend fun resume(beforeSend: () -> Unit): JSONObject {
                        check(!issued && resumeId != null)
                        issued = true
                        return handle.call("cron.manage", JSONObject().put("action", "resume").put("name", resumeId), beforeSend)
                    }
                }
            block(connection)
        } finally {
            handle.close()
        }
    }

    internal suspend fun writeProject(
        change: ProjectChange,
        expectedAuthentication: Long,
        beforeSend: () -> Unit,
    ): JSONObject {
        val access = NativeWorkspaceAccess.ProjectWrite(change)
        val handle = withProfile(change.profile).openScoped(expectedAuthentication, false, false, access)
        return try {
            handle.call(change.method, change.params(), beforeSend)
        } finally {
            handle.close()
        }
    }

    /** Read-only session:read projection. No subscription, acknowledgment,
     * approval reply, command text or prompt body leaves this adapter. */
    internal suspend fun pendingApprovalIds(
        profile: String,
        sessionId: String,
        expectedAuthentication: Long,
        beforeSend: () -> Unit,
    ): List<String> {
        val params = JSONObject().put("session_id", sessionId)
        val access = NativeWorkspaceAccess.ApprovalLookup(profile, sessionId)
        check(access.allows("approval.pending", params))
        val handle = withProfile(profile).openScoped(expectedAuthentication, false, false, access)
        return try {
            check(handle.contract == NativeChatContract.SessionAuthority)
            handle.call("approval.pending", params, beforeSend).verifiedApprovalIds(profile, sessionId)
        } finally {
            handle.close()
        }
    }

    /** events.since changes the reading connection's replay cursor and reconnect
     * bookkeeping. Never share that socket with chat, or attach to a session. */
    internal suspend fun pendingRequestSections(
        profile: String,
        event: RelayEvent,
        expectedAuthentication: Long,
        viewer: List<String>?,
        beforeSend: () -> Unit,
    ): List<String>? =
        withReadOnlySessionProbe(profile, event.session, expectedAuthentication, beforeSend) { read ->
            lookupRequestSections(profile, event, viewer, read)
        }

    /** events.since affects the physical connection's next open. This isolated, read-only lease
     * must never attach, acquire prompt ownership, send user input or share a chat's cursor. */
    internal suspend fun <T> withReadOnlySessionProbe(
        profile: String,
        sessionId: String,
        expectedAuthentication: Long,
        beforeSend: () -> Unit,
        block: suspend (suspend (String, JSONObject) -> JSONObject) -> T,
    ): T {
        val access = NativeWorkspaceAccess.RequestLookup(profile, sessionId)
        check(access.allows("session.active_list", JSONObject()))
        val route = withProfile(profile)
        val account = family.accountIdentity() ?: throw nativeAuthenticationChanged()

        fun guard() {
            beforeSend()
            if (family.accountIdentity() != account) throw nativeAuthenticationChanged()
            synchronized(poolLock) { route.requireAuthentication(expectedAuthentication) }
        }
        guard()
        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis,
                profile = profile,
                accountIdentity = account,
                services = family.services?.invoke(),
                isProbe = true,
            )
        synchronized(poolLock) {
            route.requireAuthentication(expectedAuthentication)
            route.requestLookups.add(socket)
        }
        try {
            route.dial(socket, isProbe = true)
            guard()
            val handle = socket.acquire(receivePrompts = false, workspace = access)
            try {
                check(handle.contract == NativeChatContract.SessionAuthority)
                return block { method, params ->
                    guard()
                    handle.call(method, params, ::guard).also { guard() }
                }
            } finally {
                handle.close()
            }
        } finally {
            socket.close()
            synchronized(poolLock) { route.requestLookups.remove(socket) }
        }
    }

    /** Query a single admission without binding, resuming or otherwise opening its conversation. */
    internal suspend fun readStoredReceipt(
        profile: String,
        sessionId: String,
        admissionId: String,
        expectedAuthentication: Long,
        beforeSend: () -> Unit,
    ): JSONObject {
        val access = NativeWorkspaceAccess.StoredReceipt(profile, sessionId, admissionId)
        val params =
            JSONObject()
                .put("session_id", sessionId)
                .put("admission_id", admissionId)
                .put("include_result", true)
        if (!access.allows("prompt.receipt", params)) throw NativeGatewayRpcException(4003, "permission_denied")
        beforeSend()
        val handle = withProfile(profile).openScoped(expectedAuthentication, false, false, access)
        return try {
            if (handle.contract != NativeChatContract.SessionAuthority) throw NativeGatewayRpcException(-32601, "method_not_found")
            handle.call("prompt.receipt", params, beforeSend = beforeSend).also { beforeSend() }
        } finally {
            handle.close()
        }
    }

    internal suspend fun callInboxRead(
        profile: String,
        sessionId: String,
        read: Boolean,
        expectedAuthentication: Long = authenticationGeneration,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        if (!nativeProfileName.matches(profile) || sessionId.isBlank()) {
            throw NativeGatewayRpcException(4003, "permission_denied")
        }
        val params = JSONObject().put("session_id", sessionId).put("read", read)
        val access = NativeWorkspaceAccess.InboxRead(profile, sessionId)
        if (!access.allows("inbox.read", params)) throw NativeGatewayRpcException(4003, "permission_denied")
        val handle = withProfile(profile).openScoped(expectedAuthentication, false, false, access)
        return try {
            if (handle.contract != NativeChatContract.SessionAuthority) {
                throw NativeGatewayRpcException(-32601, "method_not_found")
            }
            handle.call("inbox.read", params, beforeSend = beforeSend)
        } finally {
            handle.close()
        }
    }

    suspend fun describeRuntime(
        expectedAuthentication: Long = authenticationGeneration,
        onContract: (NativeChatContract) -> Unit = {},
    ): RuntimeSummary {
        val handle = open(expectedAuthentication = expectedAuthentication, receivePrompts = false)
        onContract(handle.contract)
        return try {
            handle.call("runtime.describe", JSONObject()).toRuntimeSummary()
        } finally {
            handle.close()
        }
    }

    suspend fun callGroup(
        method: String,
        params: JSONObject = JSONObject(),
    ): JSONObject = withGroupConnection { call -> call(method, params) }

    /** An explicitly selected room attachment. Never queue or reopen it when connectivity changes. */
    internal suspend fun readGroupFile(
        profile: String,
        params: JSONObject,
        allowed: () -> Boolean,
    ): JSONObject {
        require(profile == routeProfile)
        val method = "groups.attachment.download"
        val login = authenticationGeneration
        val grant = phoneProfileAccess(profile)
        val services = family.services?.invoke()
        val target = services?.groupTarget(method, profile, params)
        val epoch = if (services != null && target != null) services.epochFor(target) else null

        fun verify() {
            check(authenticationGeneration == login && grant.current && allowed()) { "群聊或附件权限已变化" }
            if (services != null && target != null) {
                if (!services.isCurrent(target) || epoch != services.epochFor(target)) {
                    throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
                }
                services.gatewayReads(profile).forEach { services.requireRead(it, manual = true) }
                services.requireRead(target, manual = true)
            }
        }
        verify()
        return withGroupConnection(beforeSend = ::verify) { read ->
            read(method, params).also { verify() }
        }
    }

    internal suspend fun <T> withGroupLookup(
        profile: String,
        expectedAuthentication: Long,
        beforeSend: () -> Unit,
        block: suspend (GroupRpc) -> T,
    ): T {
        val access = NativeWorkspaceAccess.GroupLookup(profile)
        val handle = withProfile(profile).openScoped(expectedAuthentication, false, false, access)
        return try {
            if (handle.contract != NativeChatContract.SessionAuthority) throw NativeGatewayRpcException(-32601, "method_not_found")
            block { method, params -> handle.call(method, params, beforeSend) }
        } finally {
            handle.close()
        }
    }

    /** Read-only room snapshots. Mutating RPCs and their confirmation reads keep the original path. */
    internal suspend fun <T> withRoomReads(
        profile: String,
        manual: Boolean,
        rooms: Set<String>? = null,
        block: suspend (GroupRpc) -> T,
    ): T {
        require(profile == routeProfile)
        val services = family.services?.invoke() ?: return withGroupConnection(block)
        val access = RoomReadAccess(services, profile, phoneProfileAccess(profile), manual)
        access.beforeOpen(rooms)
        return withGroupConnection { call -> block(access.restrict(call)) }
    }

    suspend fun <T> withGroupConnection(block: suspend (suspend (String, JSONObject) -> JSONObject) -> T): T =
        withGroupConnection(beforeSend = {}, block = block)

    suspend fun <T> withGroupConnection(
        beforeSend: () -> Unit,
        onMessageWritten: () -> Unit = {},
        block: suspend (suspend (String, JSONObject) -> JSONObject) -> T,
    ): T {
        val handle = openScoped(authenticationGeneration, false, false, NativeWorkspaceAccess.Groups)
        return try {
            if (handle.contract != NativeChatContract.SessionAuthority) throw NativeGatewayRpcException(-32601, "method_not_found")
            block { method, params ->
                val request = JSONObject(params.toString())
                if (method == "groups.send") {
                    handle.sendGroupMessage(request, beforeSend, onMessageWritten)
                } else {
                    handle.call(method, request, beforeSend = beforeSend)
                }
            }
        } finally {
            handle.close()
        }
    }

    private fun newSocketSlot(account: String): SocketSlot {
        val connGen = ++family.connectionGeneration
        val connection =
            NativeGatewaySocket(
                rpcTimeoutMillis,
                reverseRequests,
                replayEpochs,
                ::notifyDirectoryChanged,
                ::retireIfUnused,
                checkNotNull(routeProfile),
                account,
                ::notifyGroupsChanged,
                ::notifyBtwEvent,
                connGen,
                ::notifyBackgroundEvent,
                ::notifyMoaEvent,
                ::notifyReactionEvent,
                ::notifyModelCatalogChanged,
                onDevice = family.phone != null,
                services = family.services?.invoke(),
                stoppedPhoneWork = family.stoppedPhoneWork,
                deviceEndpoint =
                    family.deviceContext?.let { app ->
                        val bot = checkNotNull(routeProfile)
                        val authGen = family.generation
                        val isOnDevice = family.phone != null
                        val serverOrigin = origin.toString().trimEnd('/')
                        val grantStore = if (isOnDevice) MobileGrantStore.forContext(app) else null
                        val calendarHandler: (suspend (LocalCalendarOwnership, JSONObject, () -> Boolean) -> LocalCalendarResponse)? =
                            if (isOnDevice && grantStore != null) {
                                val taskHandler =
                                    PhoneCalendarTaskHandler(
                                        backend = AndroidCalendarProviderBackend(app),
                                        grantStore = grantStore,
                                        policyEngine = MobileGrantPolicyEngine(grantStore),
                                        ledger =
                                            DurableLocalCalendarIdempotencyLedger(
                                                SharedPrefsLocalCalendarReceiptStorage(app, account),
                                            ),
                                        activeScopeCheck = { ownership ->
                                            family.phoneAccessActive &&
                                                family.accountIdentity() == ownership.subject.accountIdentity &&
                                                phoneProfileAccess(ownership.subject.botProfile).current
                                        },
                                        confirmer = LocalCalendarConfirmationHub,
                                    )
                                taskHandler::handleSuspending
                            } else {
                                null
                            }
                        PhoneEndpoint(
                            app,
                            account,
                            bot,
                            selected = { family.phoneAccessActive && family.accountIdentity() == account },
                            profileAccess = { phoneProfileAccess(bot) },
                            selectedFast = {
                                family.phoneAccessActive && family.generation == authGen && family.accountActiveSnapshot()
                            },
                            serverOrigin = serverOrigin,
                            calendarSubjectProvider = {
                                if (grantStore != null) {
                                    val preferredDeviceId =
                                        family.storage?.let { storage ->
                                            runCatching {
                                                MobileRegistration(app, storage, bot, previous = false).activeDeviceId
                                            }.getOrNull()
                                        }
                                    resolveActiveCalendarSubject(
                                        account,
                                        bot,
                                        serverOrigin,
                                        grantStore,
                                        localCalendarHandlerEnabled = true,
                                        preferredDeviceId = preferredDeviceId,
                                    )
                                } else {
                                    null
                                }
                            },
                            calendarHandler = calendarHandler,
                            inForegroundProvider = { AndroidUpdates.isAppProcessForeground(app) },
                            weeklyReminder =
                                if (isOnDevice) {
                                    family.storage?.takeIf { it.identity == account }?.let { storage ->
                                        localWeeklyReminderRoute(app, storage, serverOrigin, account, bot) {
                                            family.phoneAccessActive &&
                                                family.generation == authGen &&
                                                family.accountActiveSnapshot() &&
                                                family.accountIdentity() == account &&
                                                phoneProfileAccess(bot).current
                                        }
                                    }
                                } else {
                                    null
                                },
                        )
                    },
            )
        return SocketSlot(connection, poolScope.async(start = CoroutineStart.LAZY) { dial(connection) })
    }

    private fun notifyModelCatalogChanged(connection: NativeGatewaySocket) {
        synchronized(poolLock) {
            if (pooled?.connection === connection && !connection.isClosed) {
                mutableModelCatalogChanges.tryEmit(connection.connectionGeneration)
            }
        }
    }

    private fun notifyGroupsChanged(
        connection: NativeGatewaySocket,
        hint: GroupChangeHint,
    ) {
        synchronized(poolLock) {
            if (pooled?.connection === connection && !connection.isClosed) {
                mutableGroupChanges.tryEmit(hint)
                val default = family.routes[family.directory?.defaultProfile]
                if (this === family.primary) default?.mutableGroupChanges?.tryEmit(hint)
                if (this === default) family.primary.mutableGroupChanges.tryEmit(hint)
            }
        }
    }

    private fun notifyBtwEvent(
        connection: NativeGatewaySocket,
        signal: BtwCompleteSignal,
    ) {
        synchronized(poolLock) {
            if (pooled?.connection === connection && !connection.isClosed) {
                mutableBtwEvents.tryEmit(signal)
            }
        }
    }

    private fun notifyBackgroundEvent(
        connection: NativeGatewaySocket,
        signal: BackgroundCompleteSignal,
    ) {
        synchronized(poolLock) {
            if (pooled?.connection === connection && !connection.isClosed) {
                mutableBackgroundEvents.tryEmit(signal)
            }
        }
    }

    private fun notifyMoaEvent(
        connection: NativeGatewaySocket,
        signal: MoaEventSignal,
    ) {
        synchronized(poolLock) {
            if (pooled?.connection === connection && !connection.isClosed) {
                mutableMoaEvents.tryEmit(signal)
            }
        }
    }

    private fun notifyReactionEvent(
        connection: NativeGatewaySocket,
        signal: MessageReactionSignal,
    ) {
        synchronized(poolLock) {
            if (pooled?.connection === connection && !connection.isClosed) {
                mutableReactionEvents.tryEmit(signal)
            }
        }
    }

    private fun notifyDirectoryChanged(
        connection: NativeGatewaySocket,
        hint: DirectoryHint,
    ) {
        synchronized(poolLock) {
            if (pooled?.connection === connection && !connection.isClosed) {
                mutableDirectoryChanges.tryEmit(hint)
                val default = family.routes[family.directory?.defaultProfile]
                if (this === family.primary) default?.mutableDirectoryChanges?.tryEmit(hint)
                if (this === default) family.primary.mutableDirectoryChanges.tryEmit(hint)
            }
        }
    }

    private fun retireIfUnused(connection: NativeGatewaySocket) {
        val retired =
            synchronized(poolLock) {
                val slot = pooled ?: return
                if (slot.connection !== connection || slot.waiting != 0 || connection.hasConsumers()) return
                // Keep the profile socket used by model.options only while a picker is visible.
                if (!connection.isClosed && mutableModelCatalogChanges.subscriptionCount.value > 0) return
                pooled = null
                slot
            }
        retired.connection.close()
        retired.dial.cancel()
    }

    private suspend fun ticketedRequest(endpoint: HttpUrl): Request {
        family.phone?.let { return it.socket(endpoint) }
        // No ticket or socket is ever queued for replay. A direct action can start only after a
        // previous server-specified wait has elapsed.
        family.services?.invoke()?.let { it.requireRead(it.rest("/api/auth/ws-ticket", "POST"), manual = true) }
        val mint =
            Request
                .Builder()
                .url(ticketUrl)
                .post(OneShotRequestBody())
                .build()
        val metadata = dashboardJson(mint, MAX_TICKET_BYTES)
        val ticket = metadata.opt("ticket") as? String
        val lifetime = metadata.nativeInteger("ttl_seconds")
        if (ticket == null || !ticketFormat.matches(ticket) || lifetime == null || lifetime <= 0) {
            throw ApiException("暂时连不上服务")
        }
        currentCoroutineContext().ensureActive()
        return Request
            .Builder()
            .url(endpoint)
            .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, $TICKET_PROTOCOL_PREFIX$ticket")
            .build()
    }

    /** One foreground recording or speech paragraph, one fresh grant, no chat frames or replay. */
    internal suspend fun <T> withVoiceSocket(
        stream: VoiceStreamPath,
        permitted: () -> Boolean,
        purpose: VoiceStreamPurpose = VoiceStreamPurpose.Dictation,
        block: suspend (NativeVoiceSocket) -> T,
    ): T {
        val profile = routeProfile ?: throw ApiException("请选择语音 Bot")
        val generation = authenticationGeneration
        val account = family.accountIdentity() ?: throw nativeAuthenticationChanged()
        val services = family.services?.invoke()
        val target = services?.socket(profile, stream)
        val route = if (services != null && target != null) services.epochFor(target) else null

        fun checkScope() {
            if (!permitted() || family.accountIdentity() != account) throw nativeAuthenticationChanged()
            synchronized(poolLock) {
                requireAuthentication(generation)
                val directory = family.directory ?: throw nativeAuthenticationChanged()
                if (profile == "all" || profile == "current" && directory.defaultProfile != profile) {
                    throw ApiException("无法确认语音 Bot")
                }
            }
        }

        suspend fun checkDial() {
            currentCoroutineContext().ensureActive()
            checkScope()
            if (services == null || target == null) return
            if (family.services?.invoke() !== services) throw nativeAuthenticationChanged()
            if (services.epochFor(target) != route) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
            services.requireRead(target, manual = true)
        }
        if (!permitted()) throw nativeAuthenticationChanged()
        if (synchronized(poolLock) { family.directory == null }) profileDirectory()
        // A ticket is single-use. A failed second check discards it without opening or retrying the stream.
        checkDial()
        val url = buildVoiceStreamUrl(base, stream, profile, purpose)
        val request = ticketedRequest(url)
        checkDial()
        val channel = NativeVoiceSocket(stream, ::checkScope, services?.begin(requireNotNull(target)))
        try {
            synchronized(poolLock) {
                requireAuthentication(generation)
                liveAudio.add(channel)
                channel.dial(family.upgradeClient, request)
            }
            if (withTimeoutOrNull(openTimeoutMillis) { channel.awaitReady() } == null) {
                channel.openTimedOut()
                throw ApiException("语音连接超时")
            }
            checkScope()
            return block(channel)
        } finally {
            channel.close()
            synchronized(poolLock) { liveAudio.remove(channel) }
        }
    }

    private suspend fun dial(
        connection: NativeGatewaySocket,
        isProbe: Boolean = false,
    ) {
        var socket: WebSocket? = null
        try {
            routeProfile?.let { bot ->
                family.services?.invoke()?.let { it.requireRead(it.socket(bot, probe = isProbe), manual = true) }
            }
            val request = ticketedRequest(socketUrl)
            connection.connecting()
            socket = family.upgradeClient.newWebSocket(request, connection)
            if (withTimeoutOrNull(openTimeoutMillis) { connection.awaitReady() } == null) {
                connection.openTimedOut()
                throw ApiException("暂时连不上服务", retryable = true)
            }
            connection.sendHello()
        } catch (failure: Exception) {
            connection.close()
            socket?.cancel()
            throw failure
        }
    }

    private suspend fun dashboardJson(
        request: Request,
        limit: Long,
    ): JSONObject {
        val call = (if (request.method == "GET") directoryHttp else http).newCall(request)
        return withTimeoutOrNull(openTimeoutMillis) {
            call.awaitResponse(
                onFailure = { ApiException("暂时连不上服务", retryable = true) },
            ) { response ->
                try {
                    readJson(response, limit)
                } catch (failure: ApiException) {
                    throw failure
                } catch (_: IOException) {
                    throw ApiException("暂时连不上服务", retryable = true)
                } catch (_: JSONException) {
                    throw ApiException("暂时连不上服务")
                }
            }
        } ?: throw ApiException("暂时连不上服务", retryable = true)
    }

    private fun readJson(
        response: Response,
        limit: Long,
    ): JSONObject {
        if (!response.isSuccessful) throw gatewayHttpError(response.code, retryAfterHeader = response.header("Retry-After"))
        val body = response.body.source()
        if (body.request(limit + 1)) throw ApiException("暂时连不上服务")
        return JSONObject(body.readUtf8())
    }
}

/** A verified JSON-RPC rejection, as opposed to a request whose response was lost. */
internal class NativeGatewayRpcException(
    val code: Int,
    val reason: String,
    val groupNotAdmitted: Boolean = false,
) : Exception("暂时无法使用")

internal fun gatewayHttpError(
    code: Int,
    upgrading: Boolean = false,
    retryAfterHeader: String? = null,
) = ApiException(
    if (code == 401) "请重新登录" else "暂时连不上服务",
    httpCode = code,
    retryable = code >= 500 || code in setOf(408, 429) || (upgrading && code == 403),
    retryAfterHeader = retryAfterHeader?.trim()?.takeIf { (code == 429 || code == 503) && it.length in 1..64 },
)

internal fun nativeAuthenticationChanged() = ApiException("请重新登录")
