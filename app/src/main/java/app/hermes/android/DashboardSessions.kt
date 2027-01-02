package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal const val LOGIN_EXPIRED_MESSAGE = "登录已过期，请重新登录。"

internal fun shouldPreservePhoneLoginOnExit(
    preserveRequested: Boolean,
    exitingStandalone: Boolean,
): Boolean = preserveRequested || exitingStandalone

internal fun serverRemovalExplanation(
    site: String,
    locale: HermesLocale,
    resources: Resources,
): String = resources.getString(R.string.parity_start_remove_impact, locale.isolateTitle(site))

/** Local storage digest only. Never retain a signed-out account, session or API. */
internal class ReminderExitReview(
    val identity: String,
) {
    var unconfirmed = false
}

/** Only the current account or its immediate sign-out screen may repair that account's cancellations. */
internal class ReminderExitReviews private constructor(
    private val pending: Map<String, ReminderExitReview>,
    private val signedOutExit: ReminderExitReview?,
) {
    constructor() : this(emptyMap(), null)

    fun forOwner(identity: String?): ReminderExitReview? = if (identity == null) signedOutExit else pending[identity]

    fun hasOther(identity: String?): Boolean = pending.size > 1 || (pending.isNotEmpty() && forOwner(identity) == null)

    fun record(
        exit: ReminderExitReview,
        signedOut: Boolean,
    ): ReminderExitReviews =
        if (exit.unconfirmed) {
            ReminderExitReviews(pending + (exit.identity to exit), exit.takeIf { signedOut })
        } else {
            this
        }

    fun endExitContext() = if (signedOutExit == null) this else ReminderExitReviews(pending, null)

    fun finish(
        exit: ReminderExitReview,
        identity: String?,
        saved: Boolean,
    ): ReminderExitReviews =
        if (saved && forOwner(identity) === exit) {
            ReminderExitReviews(pending - exit.identity, null)
        } else {
            this
        }
}

internal class DashboardAccount(
    val api: Api,
    val storage: AccountStorageScope,
    userId: String,
) {
    val reminderOwner = ResultReminderOwner(storage.key, api.origin.toString(), userId)

    // In-memory handoff only. The new account must independently revalidate access.
    var taskDestination: TaskDestination? = null
    var startupHandoff: PhoneStartupHandoff? = null

    init {
        api.nativeGateway.bindStorage(storage)
    }

    private val views = mutableSetOf<() -> Unit>()

    fun attachView(onLeave: () -> Unit): () -> Unit {
        views.add(onLeave)
        return { views.remove(onLeave) }
    }

    fun lockViews() {
        taskDestination = null
        startupHandoff = null
        val attached = views.toList()
        views.clear()
        attached.forEach { it() }
    }
}

/** The first roster can revoke a cached Bot even if the following active-profile request never returns. */
internal suspend fun readPhoneStartupDirectory(
    gateway: NativeGateway,
    storage: AccountStorageScope,
    onRoster: (Set<String>) -> Unit,
): NativeProfileDirectory {
    gateway.bindStorage(storage)
    val stopObserving = gateway.observeRestrictions(onRoster)
    return try {
        val directory = gateway.profileDirectory()
        if (directory.defaultProfile !in directory.profiles) throw GatewayIssue("directory")
        directory
    } finally {
        stopObserving()
    }
}

/** Activity, accessibility and the reminder service share one revocable connection in this process. */
internal fun resumePhoneSetup(
    hasAccount: Boolean,
    resumeHome: String?,
    rememberedMode: Boolean?,
    noSites: Boolean,
): Boolean = !hasAccount && (resumeHome != null || (rememberedMode ?: noSites))

internal class AccountProbeBackoff(
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val retryAtMs = ConcurrentHashMap<String, Long>()

    private fun keyFor(
        originKey: String,
        identity: NativeAccountIdentity?,
    ): String = if (identity != null) "$originKey|${identity.provider}|${identity.userId}" else originKey

    private fun isKeyBlocked(key: String): Boolean {
        val blockedUntil = retryAtMs[key] ?: return false
        if (elapsedMs() < blockedUntil) return true
        retryAtMs.remove(key, blockedUntil)
        return false
    }

    fun isBlocked(
        originKey: String,
        identity: NativeAccountIdentity? = null,
    ): Boolean {
        if (identity != null && isKeyBlocked(keyFor(originKey, identity))) return true
        return isKeyBlocked(originKey)
    }

    fun preserveFrom(
        originKey: String,
        target: Api,
        failure: ApiException?,
        identity: NativeAccountIdentity? = target.identity,
    ) {
        val meRemaining = target.services.remainingRetryAfterMs(target.services.rest("/api/auth/me")) ?: 0L
        val refreshRemaining =
            target.services.remainingRetryAfterMs(target.services.rest("/api/auth/native/refresh", "POST")) ?: 0L
        val headerRemaining =
            if (failure != null && failure.httpCode in setOf(429, 503)) {
                retryAfterMillis(failure.retryAfterHeader, null, System.currentTimeMillis()) ?: 0L
            } else {
                0L
            }
        val remaining = maxOf(meRemaining, refreshRemaining, headerRemaining)
        if (remaining > 0L) {
            retryAtMs.merge(keyFor(originKey, identity), elapsedMs() + remaining, ::maxOf)
        }
    }

    fun clear(
        originKey: String,
        identity: NativeAccountIdentity? = null,
    ) {
        if (identity != null) {
            retryAtMs.remove(keyFor(originKey, identity))
            retryAtMs.remove(originKey)
        } else {
            val prefix = "$originKey|"
            retryAtMs.keys.removeIf { it == originKey || it.startsWith(prefix) }
        }
    }
}

internal class SwitchSequenceGate {
    private val current = AtomicLong(0L)
    private var ownerSeq: Long = 0L

    /** Capture immediately on click before any async pre-work runs. */
    @Synchronized
    fun begin(): Long = current.incrementAndGet()

    @Synchronized
    fun isCurrent(ticket: Long): Boolean = ticket > 0L && current.get() == ticket

    @Synchronized
    fun claimOwnerIfCurrent(ticket: Long): Boolean {
        if (ticket <= 0L || current.get() != ticket) return false
        ownerSeq = ticket
        return true
    }

    @Synchronized
    fun releaseOwner(ticket: Long): Boolean {
        if (ticket <= 0L || ownerSeq != ticket) return false
        ownerSeq = 0L
        return true
    }

    @Synchronized
    fun invalidate() {
        current.incrementAndGet()
        ownerSeq = 0L
    }
}

internal fun readIdentityForColdStart(readIdentity: () -> NativeAccountIdentity?): Pair<NativeAccountIdentity?, String?> =
    try {
        readIdentity() to null
    } catch (_: NativeSignInException) {
        null to "旧登录已过期，本机暂时无法清除旧凭据，请重新登录或切换服务器。"
    }

internal class DashboardSessions(
    private val context: Context,
    private val discoveryTransport: OkHttpClient? = null,
    private val createApi: (Context, HttpUrl) -> Api = ::Api,
    elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val deactivateApi: (Api) -> Unit = Api::deactivate,
    createCompanionTermuxApi: ((Context, TermuxEndpointValidation.Accepted) -> Api)? = null,
    private val resourcesProvider: () -> Resources = { context.currentHermesResources() },
) {
    private val discoveryTransportProvider: (HttpUrl) -> OkHttpClient = { origin ->
        discoveryTransport ?: DebugLoopbackTransport.configure(context, origin, Api.defaultBaseTransport)
    }
    private val companionTermuxApiFactory:
        (Context, TermuxEndpointValidation.Accepted, () -> Boolean) -> Api =
        if (createCompanionTermuxApi != null) {
            { ctx, endpoint, _ -> createCompanionTermuxApi(ctx, endpoint) }
        } else {
            { ctx, endpoint, canPersist ->
                Api.forCompanionTermux(
                    ctx = ctx,
                    endpoint = endpoint,
                    transport = discoveryTransportProvider(endpoint.origin),
                    canPersistCredentials = canPersist,
                )
            }
        }
    private val accountTransitionRevision = AtomicLong(0L)
    private val termuxAuthGeneration = AtomicLong(0L)
    private val termuxLaunchDeviceId = UUID.randomUUID().toString()

    internal fun currentAccountGeneration(): Long = accountTransitionRevision.get()

    private fun beginTermuxAuth(): Long = termuxAuthGeneration.incrementAndGet()

    private fun invalidateTermuxAuth() {
        termuxAuthGeneration.incrementAndGet()
    }

    private fun isTermuxAuthCurrent(ticket: Long): Boolean = ticket > 0L && termuxAuthGeneration.get() == ticket

    internal val handoffNotifications by lazy { MobileHandoffNotifications(context, this) }
    private val accountProbeBackoff = AccountProbeBackoff(elapsedMs)
    private val store = DashboardServerStore(context)
    private val termuxStore = TermuxCompanionStore(context)
    private var loginRequests = LoginRequests(discoveryTransportProvider, resources = resourcesProvider)

    @Volatile internal var lostPhone = false
        private set
    private val phonePrefs = context.getSharedPreferences("phone_entry", Context.MODE_PRIVATE)

    @Volatile private var phoneReminderLogin: PhoneReminderLogin? = null
    internal var phoneSheet by mutableStateOf(false)
        private set

    @Volatile internal var resumeHome: String? = null
        private set
    internal var phoneStartupBots by mutableStateOf<Set<String>?>(null)
        private set
    private var pendingPhoneStartupHandoff: PhoneStartupHandoff? = null

    internal fun updatePhoneStartupHandoff(handoff: PhoneStartupHandoff?) {
        pendingPhoneStartupHandoff =
            if (account == null &&
                phoneSheet &&
                handoff != null &&
                handoff.home == resumeHome &&
                phoneStartupBots?.contains(handoff.bot) != false
            ) {
                handoff
            } else {
                null
            }
    }

    internal fun clearPhoneStartupHandoff() {
        pendingPhoneStartupHandoff = null
    }

    val migration = LocalDataMigration(context)
    var servers by mutableStateOf(store.servers)
        private set
    var selected by mutableStateOf(store.active)
        private set

    @Volatile private var api: Api? = null
    private val secondary = ConcurrentHashMap<DashboardServer, Api>()
    private val switchGate = SwitchSequenceGate()
    var switching by mutableStateOf<DashboardServer?>(null)
        private set
    var account by mutableStateOf<DashboardAccount?>(null)
        private set
    var legacyOffer by mutableStateOf<DashboardAccount?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var companionTermux by mutableStateOf(termuxStore.read())
        private set
    var companionTermuxError by mutableStateOf<String?>(null)
        private set
    internal var companionTermuxLaunchResult by mutableStateOf<TermuxRunCommandDispatchResult?>(null)
        private set
    val isCompanionTermuxConnected: Boolean get() = api?.termuxEndpoint != null
    private var reminderExits by mutableStateOf(ReminderExitReviews())

    internal fun finishReminderExit(
        exit: ReminderExitReview,
        saved: Boolean,
    ) {
        reminderExits = reminderExits.finish(exit, account?.storage?.identity, saved)
    }

    // A folder or credential failure may mask the cancellation error. Preserve both outcomes for this exit.
    private fun recordReminderExitFailure(
        exit: ReminderExitReview?,
        failure: Exception,
    ): Boolean {
        if (exit == null) return false
        if (failure is ReminderCancellationNotSaved) exit.unconfirmed = true
        reminderExits = reminderExits.record(exit, signedOut = account == null)
        return failure is ReminderCancellationNotSaved
    }

    var credentialRevision by mutableIntStateOf(0)
        private set

    init {
        selected?.let { site ->
            // A saved server selection can outlive a process killed mid-switch, before the phone XML was cleared.
            phoneReminderLogin = phonePrefs.savedPhoneEntry().login
            if (phoneReminderLogin != null) forgetPhoneLogin()
            if (site.isCleartextHttp) {
                // An older address selection could mark a site active before constructing its TLS account.
                store.deselect()
                selected = null
            } else {
                val target =
                    store
                        .resolveStartupServer(servers, site, store.launchPolicy(), ::hasSavedCredentials)
                        ?.takeIf { !it.isCleartextHttp && it in servers }
                        ?: site
                if (target != site) {
                    store.select(target)
                    selected = target
                }
                select(target)
            }
        }
        if (account == null && legacyOffer == null) {
            val saved = phonePrefs.savedPhoneEntry()
            if (selected == null) {
                resumeHome = saved.home
                phoneReminderLogin = saved.login
            }
            phoneSheet = resumePhoneSetup(false, resumeHome, saved.mode, selected == null && servers.isEmpty())
        }
    }

    private fun coldReminderLoginEligible(login: PhoneReminderLogin): Boolean =
        login === phoneReminderLogin &&
            selected == null &&
            switching == null &&
            legacyOffer == null &&
            !lostPhone &&
            reminderExits.forOwner(login.identity) == null

    /** No DashboardSessions monitor here. Only read-only reminder review may check cold recovery eligibility. */
    internal fun coldReminderRecoveryLogin(): PhoneReminderLogin? {
        val login = phoneReminderLogin ?: return null
        val expectedHome = resumeHome ?: return null

        fun current(): Boolean =
            account == null &&
                phoneSheet &&
                resumeHome == expectedHome &&
                expectedHome == login.home &&
                coldReminderLoginEligible(login)

        if (!current()) return null
        return login.takeIf { it.confirmed(context, phonePrefs) && current() }
    }

    internal fun livePhoneReminderLogin(): PhoneReminderLogin? {
        val live = account ?: return null
        if (live.api.phone == null || live.api.phone.binding.isStandaloneRuntime || !live.signedInForReminders()) {
            return null
        }
        return phoneReminderLogin?.takeIf { it.identity == live.storage.identity }
    }

    /** No DashboardSessions monitor here. Delivery already holds the reminders lock. */
    internal fun coldReminderRecipient(entry: MobileReminder): MobileReminderRecipient? {
        val login = phoneReminderLogin ?: return null
        val profile = entry.profile ?: return null

        fun current(): Boolean {
            if (!coldReminderLoginEligible(login) || phoneStartupBots?.contains(profile) == false) {
                return false
            }
            // A normal foreground reopen may finish during this delivery. Never transfer to a fresh login.
            val live = account
            if (live == null && (!phoneSheet || resumeHome != login.home)) return false
            val target = live?.api ?: api ?: return true
            val phone = target.phone ?: return false
            if (phone.binding.isStandaloneRuntime ||
                !phone.binding.alive ||
                target.identity?.userId != login.home ||
                target.identity?.provider != "device"
            ) {
                return false
            }
            if (live != null && (live.storage.identity != login.identity || !live.signedInForReminders())) return false
            return target.nativeGateway.phoneProfileAccess(profile).current
        }

        if (!current()) return null
        return login.recipient(context, phonePrefs, entry)?.takeIf { current() }
    }

    private fun forgetPhoneLogin() {
        val login = phoneReminderLogin
        phoneReminderLogin = null
        login?.end(context, phonePrefs)
        phonePrefs.edit {
            remove("active")
            remove(PHONE_REMINDER_LOGIN)
        }
        if (login != null && account == null) MobileReminderNotifications.hide(context)
    }

    private fun setupMode(local: Boolean) {
        if (account == null && legacyOffer == null) {
            forgetPhoneLogin()
            phonePrefs.edit { putBoolean("setup_local", local) }
        }
        pendingPhoneStartupHandoff = null
        phoneStartupBots = null
        resumeHome = null
        lostPhone = false
        phoneSheet = local
    }

    fun showPhone() {
        if (switching != null) return
        setupMode(true)
    }

    fun dismissPhone() = setupMode(false)

    fun cancelPhoneResume() {
        if (account == null && phoneSheet) setupMode(true)
    }

    fun leavePhone(edit: Boolean) {
        val currentPhone = account?.api?.phone ?: return
        if (currentPhone.binding.isStandaloneRuntime) {
            release()
            store.deselect()
            selected = null
            error = null
            pendingPhoneStartupHandoff = null
            phoneStartupBots = null
            resumeHome = null
            lostPhone = false
            phoneSheet = edit
            return
        }
        chooseAnother()
        setupMode(edit)
    }

    /** Keep the previous account intact until the private service and its actual Bot directory answer. */
    suspend fun enterPhone(
        access: PhoneAccess,
        source: DashboardAccount?,
        requiredReminderLogin: PhoneReminderLogin? = null,
        expectedAccountGeneration: Long? = null,
        stillAuthorized: () -> Boolean = { true },
        finishEditing: suspend () -> Unit = {},
    ) {
        val isStandalone = access.binding.isStandaloneRuntime

        fun matchesAuthorization(): Boolean =
            (expectedAccountGeneration == null || accountTransitionRevision.get() == expectedAccountGeneration) &&
                stillAuthorized()

        if (requiredReminderLogin != null &&
            (
                isStandalone ||
                    !phoneSheet ||
                    source != null ||
                    source !== account ||
                    switching != null ||
                    !coldReminderLoginEligible(requiredReminderLogin)
            )
        ) {
            throw GatewayIssue("changed")
        }
        if (!matchesAuthorization()) throw GatewayIssue("changed")
        check((isStandalone || phoneSheet) && source === account && switching == null)
        val target = Api(context, access)
        val opening = if (isStandalone) null else (requiredReminderLogin ?: phoneReminderLogin)
        var issued: PhoneReminderLogin? = null
        try {
            val identity = checkNotNull(target.identity)
            val storage = AccountStorageScope.forAccount(phoneOrigin, identity)

            fun stillOpening() =
                (isStandalone || phoneSheet) &&
                    source === account &&
                    switching == null &&
                    access.binding.alive &&
                    matchesAuthorization() &&
                    (isStandalone || opening === phoneReminderLogin) &&
                    (
                        requiredReminderLogin == null ||
                            resumeHome == requiredReminderLogin.home &&
                            coldReminderLoginEligible(requiredReminderLogin)
                    )
            val directory =
                readPhoneStartupDirectory(target.nativeGateway, storage) { allowed ->
                    if (!isStandalone && source == null && stillOpening() && resumeHome == identity.userId) {
                        phoneStartupBots = allowed
                        if (pendingPhoneStartupHandoff?.bot !in allowed) clearPhoneStartupHandoff()
                    }
                }
            currentCoroutineContext().ensureActive()
            if (!stillOpening()) throw GatewayIssue("changed")
            // Persist verified ownership off the UI thread. The live directory remains authoritative.
            val login =
                withContext(Dispatchers.IO) {
                    runCatching { BotProfileCache(context, storage.key).saveDirectory(directory) }
                    if (isStandalone) {
                        null
                    } else {
                        val continued =
                            opening?.takeIf {
                                source == null &&
                                    it.home == identity.userId &&
                                    it.identity == storage.identity &&
                                    it.confirmed(context, phonePrefs)
                            }
                        if (requiredReminderLogin != null) {
                            continued ?: throw GatewayIssue("changed")
                        } else {
                            continued ?: PhoneReminderLogin(identity.userId, storage.identity).also {
                                issued = it
                                it.issue(context)
                            }
                        }
                    }
                }
            currentCoroutineContext().ensureActive()
            if (!stillOpening()) throw GatewayIssue("changed")
            // Keep the active IME and composing text in place until the user finishes the edit.
            if (!isStandalone && source == null && pendingPhoneStartupHandoff?.editing == true) {
                finishEditing()
                currentCoroutineContext().ensureActive()
                if (!stillOpening()) throw GatewayIssue("changed")
            }
            if (requiredReminderLogin != null && login !== requiredReminderLogin) throw GatewayIssue("changed")
            val handoff =
                if (isStandalone) {
                    null
                } else {
                    pendingPhoneStartupHandoff?.takeIf {
                        source == null &&
                            it.home == identity.userId &&
                            it.accountKey == storage.key &&
                            it.bot in directory.profiles
                    }
                }
            if (!isStandalone) {
                pendingPhoneStartupHandoff = null
                phoneStartupBots = null
            }
            val previousStandaloneAccess =
                if (isStandalone) {
                    account?.api?.phone?.takeIf { it.binding.isStandaloneRuntime && it.binding !== access.binding }
                } else {
                    null
                }
            if (isStandalone) {
                if (!stillOpening()) throw GatewayIssue("changed")
                release(continuing = phoneReminderLogin, preservePhoneLogin = true, stopStandaloneOnExit = false)
                if (previousStandaloneAccess != null) {
                    StandaloneRuntimeLaunchers.current()?.stopSessionForAccess(context, previousStandaloneAccess)
                }
            } else {
                release(continuing = login)
            }
            store.deselect()
            selected = null
            api = target
            val next =
                DashboardAccount(target, storage, identity.userId).apply {
                    startupHandoff = handoff
                }
            if (!isStandalone) {
                phoneReminderLogin = login
            }
            enter(next)
            if (account !== next) throw GatewayIssue("changed")
            if (!isStandalone && login != null) {
                phonePrefs.edit {
                    putString("active", identity.userId)
                    putString(PHONE_REMINDER_LOGIN, login.epoch)
                }
            }
            access.binding.onLost = {
                runOnMainThread {
                    if (api === target) {
                        if (isStandalone) {
                            chooseAnother()
                            error = resourcesProvider().getString(R.string.standalone_runtime_error_connect_failed)
                        } else {
                            chooseAnother()
                            // A lost service is an interrupted operation, not consent to start a new one.
                            setupMode(true)
                            lostPhone = true
                        }
                    }
                }
            }
            phoneSheet = false
            if (!isStandalone) {
                resumeHome = null
            }
        } finally {
            issued?.takeUnless { it === phoneReminderLogin }?.end(context)
            if (api !== target) target.deactivate()
        }
    }

    private fun connect(server: DashboardServer): Api? {
        if (server.isCleartextHttp) {
            error = HTTPS_LOGIN_REQUIRED
            return null
        }
        error = null
        if (server == selected) api?.let { return it }
        if (account != null || legacyOffer != null) {
            error = "请先核对目标服务器的账号。"
            return null
        }
        return try {
            migration.discardLegacyLoginHint()
            release()
            store.select(server)
            selected = store.active
            servers = store.servers
            createApi(context, server.origin).also { api = it }
        } catch (_: Exception) {
            error = "无法打开本机的服务器记录，请重试。"
            null
        }
    }

    fun select(server: DashboardServer) {
        val target = connect(server) ?: return
        openAccount(target)
    }

    /** Captures a click-time switch token so late async pre-work cannot overwrite a newer selection. */
    fun beginSwitch(): Long {
        invalidateTermuxAuth()
        return switchGate.begin()
    }

    fun isSwitchCurrent(ticket: Long): Boolean = switchGate.isCurrent(ticket)

    // A switch is committed on the UI dispatcher only after both the remote identity and its local space are usable.
    suspend fun switchTo(
        server: DashboardServer,
        expectedSwitchSeq: Long? = null,
    ): String? = switchToWithOutcome(server, expectedSwitchSeq).error

    internal suspend fun switchToWithOutcome(
        server: DashboardServer,
        expectedSwitchSeq: Long? = null,
    ): DashboardSwitchOutcome =
        switchToTaskOutcome(
            server = server,
            destination = null,
            expectedSwitchSeq = expectedSwitchSeq,
            retained = { true },
        )

    suspend fun switchToTask(
        server: DashboardServer,
        destination: TaskDestination?,
        expectedSwitchSeq: Long? = null,
        retained: () -> Boolean,
    ): String? = switchToTaskOutcome(server, destination, expectedSwitchSeq, retained).error

    private suspend fun switchToTaskOutcome(
        server: DashboardServer,
        destination: TaskDestination?,
        expectedSwitchSeq: Long? = null,
        retained: () -> Boolean,
    ): DashboardSwitchOutcome {
        val source = account ?: return DashboardSwitchOutcome("原登录已结束。")
        if (expectedSwitchSeq != null && !switchGate.isCurrent(expectedSwitchSeq)) {
            return DashboardSwitchOutcome(SWITCH_CANCELLED)
        }
        if (server == selected) {
            return DashboardSwitchOutcome(if (destination == null) null else SWITCH_CANCELLED)
        }
        if (server !in servers) return DashboardSwitchOutcome("目标服务器已移除。")
        if (secondary.containsKey(server)) return DashboardSwitchOutcome("正在核对此服务器，请稍候。")
        if (accountProbeBackoff.isBlocked(server.originKey)) {
            return DashboardSwitchOutcome("目标服务器暂时冷却中，请稍后再试。")
        }
        val request = expectedSwitchSeq ?: switchGate.begin()
        if (!switchGate.claimOwnerIfCurrent(request)) return DashboardSwitchOutcome(SWITCH_CANCELLED)
        invalidateTermuxAuth()
        switching = server
        var candidate: Api? = null
        var probeFailure: ApiException? = null

        fun stillCurrent() = switchGate.isCurrent(request) && account === source && server in servers && retained()

        try {
            val target = borrow(server, ::stillCurrent)
            candidate = target
            val identity = target.identity ?: return DashboardSwitchOutcome("请先登录目标服务器。")
            if (accountProbeBackoff.isBlocked(server.originKey, identity)) {
                return DashboardSwitchOutcome("目标服务器暂时冷却中，请稍后再试。")
            }
            if (destination != null &&
                (
                    !stillCurrent() ||
                        destination.owner.server != server.originKey ||
                        !destination.owner.matches(target, credentialRevision) ||
                        destination.sessionId.isBlank()
                )
            ) {
                return DashboardSwitchOutcome(SWITCH_CANCELLED)
            }
            val verified = target.capabilities.accountInfo()
            currentCoroutineContext().ensureActive()
            if (!stillCurrent()) return DashboardSwitchOutcome(SWITCH_CANCELLED)
            if (verified == null || verified.subject != identity.userId || target.identity != identity) {
                return DashboardSwitchOutcome("无法核对目标站的登录身份，已保留当前会话。")
            }
            accountProbeBackoff.clear(server.originKey, identity)
            val storage = withContext(ioDispatcher) { migration.open(server.origin, identity, target.upgradeOwner) }
            currentCoroutineContext().ensureActive()
            if (!stillCurrent() || target.identity != identity) return DashboardSwitchOutcome(SWITCH_CANCELLED)
            val next = DashboardAccount(target, storage, identity.userId)
            if (destination != null) {
                if (!storage.owns(destination.owner.account) ||
                    destination.owner.profile !in target.nativeGateway.profileDirectory().profiles ||
                    !destination.owner.matches(target, credentialRevision)
                ) {
                    return DashboardSwitchOutcome("原 Bot 或账号权限已变化。请重新选择。")
                }
                next.taskDestination = destination
            }
            val offer = withContext(ioDispatcher) { shouldOffer(storage) }
            currentCoroutineContext().ensureActive()
            if (!stillCurrent() || target.identity != identity) return DashboardSwitchOutcome(SWITCH_CANCELLED)
            store.select(server)
            secondary.remove(server, target)
            candidate = null
            accountProbeBackoff.preserveFrom(source.api.origin.toString(), source.api, null)
            val exitingStandalone = isExitingStandalone()
            release()
            selected = server
            api = target
            error = null
            if (offer) legacyOffer = next else enter(next, preservePhoneLogin = exitingStandalone)
            return DashboardSwitchOutcome(null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ApiException) {
            probeFailure = failure
            if (!stillCurrent()) return DashboardSwitchOutcome(SWITCH_CANCELLED)
            if (failure.httpCode == 401) {
                val beforeOwnClear = credentialRevision
                var afterOwnClear = beforeOwnClear
                val message =
                    try {
                        candidate?.clearSession()
                        "目标站登录已失效，请重新登录。"
                    } catch (_: Exception) {
                        "目标站登录已失效，暂时无法清除本机凭据。"
                    } finally {
                        credentialRevision++
                        afterOwnClear = credentialRevision
                    }
                return DashboardSwitchOutcome(
                    error = message,
                    credentialRevisionBeforeOwnClear = beforeOwnClear,
                    credentialRevisionAfterOwnClear = afterOwnClear,
                )
            }
            return DashboardSwitchOutcome("暂时无法验证目标服务器，已保留当前会话。")
        } catch (_: LocalDataMigrationException) {
            return DashboardSwitchOutcome("暂时无法打开目标账号的本机数据，已保留当前会话。")
        } catch (_: Exception) {
            return DashboardSwitchOutcome("无法打开目标服务器，已保留当前会话。")
        } finally {
            candidate?.let {
                accountProbeBackoff.preserveFrom(server.originKey, it, probeFailure)
                closeSecondary(server, it)
            }
            if (switchGate.releaseOwner(request)) switching = null
        }
    }

    private suspend fun borrow(
        server: DashboardServer,
        stillCurrent: () -> Boolean = { true },
    ): Api {
        if (server == selected || server !in servers || secondary.containsKey(server)) {
            throw ApiException("服务器不可用或正在核对登录")
        }
        val createdRef = AtomicReference<Api?>(null)
        var installed = false
        var transferred = false
        var primaryFailure: Throwable? = null
        try {
            val api =
                withContext(ioDispatcher) {
                    createApi(context, server.origin).also { createdRef.set(it) }
                }
            currentCoroutineContext().ensureActive()
            if (!stillCurrent() || server == selected || server !in servers) {
                throw ApiException("服务器不可用或正在核对登录")
            }
            if (secondary.putIfAbsent(server, api) != null) {
                throw ApiException("服务器不可用或正在核对登录")
            }
            installed = true
            if (!stillCurrent() || server == selected || server !in servers) {
                throw ApiException("服务器不可用或正在核对登录")
            }
            transferred = true
            return api
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            if (!transferred) {
                val undelivered = createdRef.getAndSet(null)
                if (installed && undelivered != null) {
                    secondary.remove(server, undelivered)
                }
                undelivered?.let { resource ->
                    try {
                        withContext(NonCancellable + ioDispatcher) {
                            deactivateApi(resource)
                        }
                    } catch (cleanup: Exception) {
                        val pending = primaryFailure
                        if (pending != null) {
                            pending.addSuppressed(cleanup)
                        } else {
                            throw cleanup
                        }
                    }
                }
            }
        }
    }

    private fun closeSecondary(
        server: DashboardServer,
        target: Api,
    ) {
        if (secondary.remove(server, target)) deactivateApi(target)
    }

    fun lastProvider(server: DashboardServer): String? = store.lastProvider(server)

    private var labelRevision by mutableIntStateOf(0)

    fun label(server: DashboardServer): String? {
        labelRevision
        return store.label(server)
    }

    fun rename(
        server: DashboardServer,
        note: String,
    ): Boolean = store.rename(server, note).also { if (it) labelRevision++ }

    fun addServer(server: DashboardServer) {
        store.add(server)
        servers = store.servers
        error = null
    }

    fun confirmPrivateServer(server: DashboardServer) {
        require(server.isCleartextHttp)
        store.add(server, confirmPrivateHttp = true)
        servers = store.servers
    }

    // Public discovery must never borrow or invalidate another request's rotating native session.
    suspend fun fetchAuthProviders(server: DashboardServer): List<DashboardAuthProviderOption> = loginRequests.discover(server)

    suspend fun signInWithPassword(
        server: DashboardServer,
        provider: String,
        username: String,
        password: CharArray,
    ): String? {
        val target =
            try {
                connect(server)
            } catch (_: Exception) {
                password.fill('\u0000')
                return error
            }
        if (target == null) {
            password.fill('\u0000')
            return error
        }
        try {
            val hasExistingSession =
                try {
                    target.hasSession()
                } catch (_: NativeSignInException) {
                    return "本机暂时无法清除旧登录状态，请重试。"
                }
            if (!hasExistingSession) {
                loginRequests
                    .signIn(server) { report ->
                        target.signInWithPassword(provider, username, password, report)
                    }?.let { return it }
            }
        } finally {
            password.fill('\u0000')
        }
        if (target !== api) return "服务器已切换，请重新选择。"
        return null
    }

    suspend fun signInSecondaryWithPassword(
        server: DashboardServer,
        provider: String,
        username: String,
        password: CharArray,
    ): String? =
        try {
            signInSecondary(server) { target ->
                loginRequests.signIn(server) { report -> target.signInWithPassword(provider, username, password, report) }
            }
        } finally {
            password.fill('\u0000')
        }

    suspend fun signInSecondaryWithNous(
        server: DashboardServer,
        browser: LoginBrowser,
    ): String? =
        signInSecondary(server) { target ->
            loginRequests.signIn(server) { report -> target.signInWithNous(browser, report) }
        }

    private suspend fun signInSecondary(
        server: DashboardServer,
        login: suspend (Api) -> String?,
    ): String? {
        if (server.isCleartextHttp) return HTTPS_LOGIN_REQUIRED
        if (server == selected && api?.hasSession() == true) return null
        val owner = account ?: return SWITCH_CANCELLED
        var ephemeral: Api? = null
        return try {
            val target = borrow(server) { account === owner && server in servers }.also { ephemeral = it }
            val failure = if (target.hasSession()) null else login(target)
            currentCoroutineContext().ensureActive()
            if (account !== owner || secondary[server] !== target || server !in servers) return SWITCH_CANCELLED
            if (failure == null) {
                target.identity?.let { store.recordProvider(server, it.provider) }
                credentialRevision++
            }
            failure
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (account !== owner || server !in servers) SWITCH_CANCELLED else "无法连接该服务器，请重试。"
        } finally {
            ephemeral?.let { closeSecondary(server, it) }
        }
    }

    internal fun saveGatewayLaunchPolicy(snapshot: GatewayStartupPolicySnapshot) {
        store.saveLaunchPolicy(snapshot)
    }

    private fun hasSavedCredentials(server: DashboardServer): Boolean = savedServerCredentialUserId(server) != null

    fun savedServerCredentialUserId(server: DashboardServer): String? {
        credentialRevision
        return if (server == selected && api != null) {
            api?.userId
        } else {
            runCatching { KeystoreNativeCredentialStore(context, server.originKey).read()?.userId }.getOrNull()
        }
    }

    /**
     * Opens a short-lived authenticated [Api] for another saved and signed-in HTTPS server in
     * [servers] strictly for in-memory cross-host group pairing (`invite` -> `register`), and
     * immediately deactivates it once [block] completes.
     */
    suspend fun <T> withSavedPeerApi(
        originKey: String,
        block: suspend (Api) -> T,
    ): T {
        val targetServer =
            servers.firstOrNull { it.originKey == originKey }
                ?: throw ApiException("目标服务器不在已保存列表中", maybeAccepted = false)
        if (targetServer == selected) {
            throw ApiException("请选择另一台已登录的服务器进行跨机配对", maybeAccepted = false)
        }
        val peerApi = borrow(targetServer)
        return try {
            if (!peerApi.hasSession()) throw ApiException("目标服务器尚未登录，请先登录后再配对", maybeAccepted = false)
            block(peerApi)
        } finally {
            closeSecondary(targetServer, peerApi)
        }
    }

    suspend fun signIn(
        server: DashboardServer,
        browser: LoginBrowser,
    ): String? {
        val target = connect(server) ?: return error
        val hasExistingSession =
            try {
                target.hasSession()
            } catch (_: NativeSignInException) {
                return "本机暂时无法清除旧登录状态，请重试。"
            }
        if (!hasExistingSession) {
            loginRequests.signIn(server) { report -> target.signInWithNous(browser, report) }?.let { return it }
        }
        if (target !== api) return "服务器已切换，请重新选择。"
        return null
    }

    fun completeLogin() {
        api?.let(::openAccount)
    }

    internal fun hasCompanionTermuxCredential(rawUrl: String): Boolean {
        val accepted =
            validateTermuxLoopbackEndpoint(
                rawUrl = rawUrl,
                hasExplicitEndpointAuth = true,
                authConfiguredForOrigin = true,
            ) as? TermuxEndpointValidation.Accepted ?: return false
        return runCatching {
            KeystoreNativeCredentialStore(
                context = context,
                origin = accepted.origin.toString(),
                prefsName = TERMUX_COMPANION_CREDENTIAL_PREFS,
            ).read() != null
        }.getOrDefault(false)
    }

    /**
     * Connects to a user-managed Companion Termux native Hermes Gateway over validated loopback.
     *
     * Never modifies [DashboardServerStore], never uses `RUN_COMMAND`, and reuses the standard
     * [openAccount] / [DashboardAccount] flow without duplicating chat, tool, or approval logic.
     */
    internal fun connectCompanionTermux(
        rawUrl: String,
        hasExplicitEndpointAuth: Boolean = termuxStore.read().explicitAuthConfirmed,
        authConfiguredForOrigin: Boolean = hasCompanionTermuxCredential(rawUrl),
    ): TermuxEndpointValidation {
        val ticket = beginTermuxAuth()
        val resources = resourcesProvider()
        val validation =
            when (
                val checked =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = rawUrl,
                        hasExplicitEndpointAuth = hasExplicitEndpointAuth,
                        authConfiguredForOrigin = authConfiguredForOrigin,
                    )
            ) {
                is TermuxEndpointValidation.Accepted -> checked
                is TermuxEndpointValidation.Rejected -> {
                    companionTermuxError = termuxEndpointRejectionMessage(checked.reason)
                    return checked
                }
            }
        val activeTermux = api?.termuxEndpoint
        if (activeTermux == validation && account != null) {
            companionTermuxError = null
            return validation
        }
        val target =
            try {
                companionTermuxApiFactory(context, validation) { isTermuxAuthCurrent(ticket) }
            } catch (_: Exception) {
                if (isTermuxAuthCurrent(ticket)) {
                    companionTermuxError = resources.getString(R.string.termux_companion_error_connect_failed)
                }
                return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
            }
        val hasSession =
            try {
                target.hasSession()
            } catch (_: NativeSignInException) {
                deactivateApi(target)
                if (isTermuxAuthCurrent(ticket)) {
                    companionTermuxError = resources.getString(R.string.termux_companion_error_read_state)
                }
                return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.MISSING_EXPLICIT_AUTH)
            }
        if (!hasSession && (account != null || legacyOffer != null)) {
            deactivateApi(target)
            if (isTermuxAuthCurrent(ticket)) {
                companionTermuxError = resources.getString(R.string.termux_companion_error_sign_in_or_disconnect)
            }
            return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.MISSING_EXPLICIT_AUTH)
        }
        if (!isTermuxAuthCurrent(ticket)) {
            deactivateApi(target)
            return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.MISSING_EXPLICIT_AUTH)
        }
        termuxStore.save(validation, enabled = true, explicitAuthConfirmed = hasExplicitEndpointAuth)
        companionTermux = termuxStore.read()
        companionTermuxError = null
        val exitingStandalone = isExitingStandalone()
        release()
        store.deselect()
        selected = null
        api = target
        if (hasSession) {
            openAccount(target, preservePhoneLogin = exitingStandalone)
            if (error != null) {
                companionTermuxError = error
            } else if (account == null && legacyOffer == null) {
                companionTermuxError = resources.getString(R.string.termux_companion_error_read_state)
            }
        }
        return validation
    }

    internal suspend fun fetchCompanionTermuxAuthProviders(
        rawUrl: String,
        hasExplicitEndpointAuth: Boolean,
    ): Result<List<DashboardAuthProviderOption>> {
        val resources = resourcesProvider()
        val validation =
            when (
                val checked =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = rawUrl,
                        hasExplicitEndpointAuth = hasExplicitEndpointAuth,
                        authConfiguredForOrigin = hasExplicitEndpointAuth,
                    )
            ) {
                is TermuxEndpointValidation.Accepted -> checked
                is TermuxEndpointValidation.Rejected ->
                    return Result.failure(ApiException(termuxEndpointRejectionMessage(checked.reason)))
            }
        val probe =
            HermesLoginProtocol(
                origin = validation.origin,
                transport = companionTermuxTransport(discoveryTransportProvider(validation.origin)),
            )
        return try {
            val providers = probe.fetchAuthProviders()
            if (providers.isEmpty()) {
                Result.failure(ApiException(resources.getString(R.string.termux_companion_no_providers)))
            } else {
                Result.success(providers)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.failure(ApiException(resources.getString(R.string.termux_companion_error_fetch_providers)))
        }
    }

    private fun commitCompanionTermuxSignIn(
        ticket: Long,
        validation: TermuxEndpointValidation.Accepted,
        hasExplicitEndpointAuth: Boolean,
        target: Api,
    ): String? {
        if (!isTermuxAuthCurrent(ticket)) {
            return resourcesProvider().getString(R.string.termux_companion_error_cancelled)
        }
        termuxStore.save(validation, enabled = true, explicitAuthConfirmed = hasExplicitEndpointAuth)
        companionTermux = termuxStore.read()
        companionTermuxError = null
        val exitingStandalone = isExitingStandalone()
        release()
        store.deselect()
        selected = null
        api = target
        openAccount(target, preservePhoneLogin = exitingStandalone)
        val openError = error
        if (openError != null) {
            companionTermuxError = openError
            return openError
        }
        if (account == null && legacyOffer == null) {
            val msg = resourcesProvider().getString(R.string.termux_companion_error_sign_in_failed)
            companionTermuxError = msg
            return msg
        }
        return null
    }

    internal suspend fun signInCompanionTermuxWithPassword(
        rawUrl: String,
        provider: String,
        username: String,
        password: CharArray,
        hasExplicitEndpointAuth: Boolean,
    ): String? {
        val ticket = beginTermuxAuth()
        val resources = resourcesProvider()
        val validation =
            when (
                val checked =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = rawUrl,
                        hasExplicitEndpointAuth = hasExplicitEndpointAuth,
                        authConfiguredForOrigin = hasExplicitEndpointAuth,
                    )
            ) {
                is TermuxEndpointValidation.Accepted -> checked
                is TermuxEndpointValidation.Rejected -> {
                    password.fill('\u0000')
                    val msg = termuxEndpointRejectionMessage(checked.reason)
                    if (isTermuxAuthCurrent(ticket)) companionTermuxError = msg
                    return msg
                }
            }
        val target = companionTermuxApiFactory(context, validation) { isTermuxAuthCurrent(ticket) }
        return try {
            val failure = target.signInWithPassword(provider, username, password)
            currentCoroutineContext().ensureActive()
            if (!isTermuxAuthCurrent(ticket)) {
                return resources.getString(R.string.termux_companion_error_cancelled)
            }
            if (failure != null) {
                companionTermuxError = failure
                failure
            } else {
                commitCompanionTermuxSignIn(ticket, validation, hasExplicitEndpointAuth, target)
            }
        } catch (_: StaleTermuxAuthException) {
            resources.getString(R.string.termux_companion_error_cancelled)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val msg = resources.getString(R.string.termux_companion_error_sign_in_failed)
            if (isTermuxAuthCurrent(ticket)) companionTermuxError = msg
            msg
        } finally {
            password.fill('\u0000')
            if (api !== target) deactivateApi(target)
        }
    }

    internal suspend fun signInCompanionTermuxWithNous(
        rawUrl: String,
        browser: LoginBrowser,
        hasExplicitEndpointAuth: Boolean,
    ): String? {
        val ticket = beginTermuxAuth()
        val resources = resourcesProvider()
        val validation =
            when (
                val checked =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = rawUrl,
                        hasExplicitEndpointAuth = hasExplicitEndpointAuth,
                        authConfiguredForOrigin = hasExplicitEndpointAuth,
                    )
            ) {
                is TermuxEndpointValidation.Accepted -> checked
                is TermuxEndpointValidation.Rejected -> {
                    val msg = termuxEndpointRejectionMessage(checked.reason)
                    if (isTermuxAuthCurrent(ticket)) companionTermuxError = msg
                    return msg
                }
            }
        if (!validation.origin.isHttps) {
            val msg = resources.getString(R.string.termux_companion_nous_https_required)
            if (isTermuxAuthCurrent(ticket)) companionTermuxError = msg
            return msg
        }
        val target = companionTermuxApiFactory(context, validation) { isTermuxAuthCurrent(ticket) }
        return try {
            val failure = target.signInWithNous(browser)
            currentCoroutineContext().ensureActive()
            if (!isTermuxAuthCurrent(ticket)) {
                return resources.getString(R.string.termux_companion_error_cancelled)
            }
            if (failure != null) {
                companionTermuxError = failure
                failure
            } else {
                commitCompanionTermuxSignIn(ticket, validation, hasExplicitEndpointAuth, target)
            }
        } catch (_: StaleTermuxAuthException) {
            resources.getString(R.string.termux_companion_error_cancelled)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val msg = resources.getString(R.string.termux_companion_error_sign_in_failed)
            if (isTermuxAuthCurrent(ticket)) companionTermuxError = msg
            msg
        } finally {
            if (api !== target) deactivateApi(target)
        }
    }

    private fun retireCompanionTermuxGrants(
        origin: HttpUrl,
        exit: ReminderExitReview,
    ) {
        try {
            context.retireMobileProfiles(
                MobileProfileExit(origin.toString(), exit.identity) { true },
                retainedProfiles = emptyList(),
                onReminderFailure = { exit.unconfirmed = true },
            )
        } finally {
            PhoneFolders(context).retainProfiles(exit.identity, emptyList())
        }
    }

    /**
     * Disconnects the client from Companion Termux without touching the user-managed service.
     *
     * Cancels client calls, deactivates [Api], and when [clearCredentials] is true retires local
     * mobile-control grants and clears the stored Termux client credential for [targetOrigin]
     * (or the active/configured Termux endpoint). NEVER sends `RUN_COMMAND` and NEVER sends any
     * stop/shutdown/logout request to Termux.
     */
    fun disconnectCompanionTermux(
        clearCredentials: Boolean = false,
        targetOrigin: HttpUrl? = null,
    ) {
        val current = api
        val currentTermux = current?.termuxEndpoint
        val disconnectsActive =
            currentTermux != null && (targetOrigin == null || currentTermux.origin == targetOrigin)
        if (currentTermux == null || targetOrigin == null || disconnectsActive) {
            invalidateTermuxAuth()
        }
        var clearFailed = false
        if (disconnectsActive) {
            val exitIdentity =
                account?.takeIf { it.api === current }?.storage?.identity
                    ?: current.photoAccount
                    ?: runCatching {
                        KeystoreNativeCredentialStore(
                            context = context,
                            origin = currentTermux.origin.toString(),
                            prefsName = TERMUX_COMPANION_CREDENTIAL_PREFS,
                        ).read()?.account?.let { AccountStorageScope.forCompanionTermux(currentTermux, it).identity }
                    }.getOrNull()
            val exit = exitIdentity?.let(::ReminderExitReview)
            current.cancelLogin()
            suspendAccount()
            legacyOffer = null
            try {
                if (clearCredentials && exit != null) {
                    retireCompanionTermuxGrants(currentTermux.origin, exit)
                }
            } catch (failure: Exception) {
                val unconfirmed = recordReminderExitFailure(exit, failure)
                if (!unconfirmed) clearFailed = true
            } finally {
                if (clearCredentials) {
                    try {
                        current.clearSession()
                    } catch (_: Exception) {
                        clearFailed = true
                    }
                }
                deactivateApi(current)
                api = null
                error = null
            }
        } else if (clearCredentials) {
            val configured =
                if (targetOrigin != null) {
                    validateTermuxLoopbackEndpoint(
                        rawUrl = targetOrigin.toString(),
                        hasExplicitEndpointAuth = true,
                        authConfiguredForOrigin = true,
                    ) as? TermuxEndpointValidation.Accepted
                } else {
                    companionTermux.endpointUrl?.let { raw ->
                        validateTermuxLoopbackEndpoint(raw, true, true) as? TermuxEndpointValidation.Accepted
                    }
                }
            if (configured != null) {
                val credStore =
                    KeystoreNativeCredentialStore(
                        context = context,
                        origin = configured.origin.toString(),
                        prefsName = TERMUX_COMPANION_CREDENTIAL_PREFS,
                    )
                val savedAccount = runCatching { credStore.read()?.account }.getOrNull()
                val exit =
                    savedAccount
                        ?.let { AccountStorageScope.forCompanionTermux(configured, it).identity }
                        ?.let(::ReminderExitReview)
                try {
                    if (exit != null) {
                        retireCompanionTermuxGrants(configured.origin, exit)
                    }
                } catch (failure: Exception) {
                    val unconfirmed = recordReminderExitFailure(exit, failure)
                    if (!unconfirmed) clearFailed = true
                } finally {
                    try {
                        credStore.write(null)
                    } catch (_: Exception) {
                        clearFailed = true
                    }
                }
            }
        }
        companionTermuxError =
            if (clearFailed) resourcesProvider().getString(R.string.termux_companion_error_clear_failed) else null
        companionTermuxLaunchResult = null
        if (clearCredentials) credentialRevision++
    }

    /** Disables Companion Termux opt-in connection locally without stopping Termux itself. */
    fun disableCompanionTermux(
        clearCredentials: Boolean = false,
        targetOrigin: HttpUrl? = null,
    ) {
        disconnectCompanionTermux(clearCredentials = clearCredentials, targetOrigin = targetOrigin)
        termuxStore.setEnabled(false)
        termuxStore.setLaunchManagementOptIn(false)
        companionTermux = termuxStore.read()
        companionTermuxLaunchResult = null
    }

    /** Persists optional Termux RUN_COMMAND launch opt-in; turning off never stops Termux. */
    fun setCompanionTermuxLaunchOptIn(optIn: Boolean) {
        termuxStore.setLaunchManagementOptIn(optIn)
        companionTermux = termuxStore.read()
        if (!optIn) {
            companionTermuxLaunchResult = null
        }
    }

    internal fun termuxLaunchScope(rawUrl: String): TermuxRunCommandScope {
        val origin =
            (
                validateTermuxLoopbackEndpoint(
                    rawUrl = rawUrl,
                    hasExplicitEndpointAuth = true,
                    authConfiguredForOrigin = true,
                ) as? TermuxEndpointValidation.Accepted
            )?.origin
        val activeAccount = account?.takeIf { origin != null && it.api.termuxEndpoint?.origin == origin }
        val userId =
            activeAccount?.api?.identity?.userId
                ?: activeAccount?.storage?.identity
                ?: origin?.let {
                    runCatching {
                        KeystoreNativeCredentialStore(
                            context = context,
                            origin = it.toString(),
                            prefsName = TERMUX_COMPANION_CREDENTIAL_PREFS,
                        ).read()?.userId
                    }.getOrNull()
                }
                ?: TERMUX_LOCAL_SETUP_USER
        val botScope =
            activeAccount
                ?.api
                ?.nativeGateway
                ?.currentProfile
                ?.takeIf(String::isNotBlank)
                ?: "default"
        return TermuxRunCommandScope(
            userId = userId,
            botScope = botScope,
            deviceId = termuxLaunchDeviceId,
        )
    }

    /**
     * Issues a single-action, 60-second in-memory [TermuxRunCommandGrant], authorizes and
     * dispatches it immediately via [dispatchTermuxGatewayAction], and discards the grant.
     */
    internal fun runCompanionTermuxGatewayAction(
        action: TermuxGatewayAction,
        rawUrl: String,
        scopeOverride: TermuxRunCommandScope? = null,
        nowEpochMs: Long = System.currentTimeMillis(),
        capabilityProvider: () -> TermuxRunCommandCapability = { inspectTermuxRunCommandCapability(context) },
        serviceStarter: (Intent) -> Boolean = { context.startService(it) != null },
    ): TermuxRunCommandDispatchResult {
        val validation =
            when (
                val checked =
                    validateTermuxLoopbackEndpoint(
                        rawUrl = rawUrl,
                        hasExplicitEndpointAuth = true,
                        authConfiguredForOrigin = true,
                    )
            ) {
                is TermuxEndpointValidation.Accepted -> checked
                is TermuxEndpointValidation.Rejected -> {
                    val result = TermuxRunCommandDispatchResult.InvalidEndpoint(checked.reason)
                    companionTermuxLaunchResult = result
                    return result
                }
            }
        val optIn = termuxStore.read().launchManagementOptIn
        val scope = scopeOverride ?: termuxLaunchScope(validation.origin.toString())
        val grant =
            TermuxRunCommandGrant(
                userId = scope.userId,
                botScope = scope.botScope,
                deviceId = scope.deviceId,
                targetOrigin = validation.origin,
                allowedActions = setOf(action),
                expiresAtEpochMs = nowEpochMs + TERMUX_RUN_COMMAND_GRANT_TTL_MS,
                userOptedIn = optIn,
            )
        val result =
            dispatchTermuxGatewayAction(
                context = context,
                action = action,
                grant = grant,
                userId = scope.userId,
                botScope = scope.botScope,
                deviceId = scope.deviceId,
                targetOrigin = validation.origin,
                nowEpochMs = nowEpochMs,
                capabilityProvider = capabilityProvider,
                serviceStarter = serviceStarter,
            )
        companionTermuxLaunchResult = result
        return result
    }

    private fun termuxEndpointRejectionMessage(reason: TermuxEndpointRejection): String =
        resourcesProvider().getString(
            when (reason) {
                TermuxEndpointRejection.EMPTY -> R.string.termux_companion_error_empty
                TermuxEndpointRejection.INVALID_URL -> R.string.termux_companion_error_invalid_url
                TermuxEndpointRejection.UNSUPPORTED_SCHEME -> R.string.termux_companion_error_scheme
                TermuxEndpointRejection.NON_LOOPBACK_HOST -> R.string.termux_companion_error_host
                TermuxEndpointRejection.INVALID_PORT -> R.string.termux_companion_error_port
                TermuxEndpointRejection.CREDENTIALS_IN_URL -> R.string.termux_companion_error_credentials
                TermuxEndpointRejection.QUERY_OR_FRAGMENT -> R.string.termux_companion_error_query
                TermuxEndpointRejection.NON_ROOT_PATH -> R.string.termux_companion_error_path
                TermuxEndpointRejection.MISSING_EXPLICIT_AUTH -> R.string.termux_companion_error_auth
            },
        )

    private fun shouldOffer(storage: AccountStorageScope) =
        storage.previousIdentity != null &&
            migration.canClaimLegacy(storage) &&
            !storage.chatPreferences(context).getBoolean(DEFER_CLAIM, false)

    private fun openAccount(
        target: Api,
        preservePhoneLogin: Boolean = false,
    ) {
        val (identity, identityError) = readIdentityForColdStart { target.identity }
        if (identityError != null) {
            error = identityError
            return
        }
        val verifiedIdentity = identity ?: return
        try {
            val storage =
                target.termuxEndpoint?.let { migration.openCompanionTermux(it, verifiedIdentity) }
                    ?: migration.open(target.origin, verifiedIdentity, target.upgradeOwner)
            val next = DashboardAccount(target, storage, verifiedIdentity.userId)
            account?.let { current ->
                if (current.api === target && current.reminderOwner == next.reminderOwner) return
                suspendAccount(preservePhoneLogin = preservePhoneLogin)
            }
            if (shouldOffer(storage)) {
                accountTransitionRevision.incrementAndGet()
                legacyOffer = next
            } else {
                enter(next, preservePhoneLogin = preservePhoneLogin)
            }
        } catch (_: LocalDataMigrationException) {
            error = "暂时无法打开此账号的本机数据，请重试。"
        }
    }

    private fun enter(
        next: DashboardAccount,
        preservePhoneLogin: Boolean = false,
    ) {
        if (next.api !== api) return
        val currentOwner = next.api.reminderOwner(next.storage.key)
        if (currentOwner == null && !next.api.hasSession()) {
            signOut(next.api, LOGIN_EXPIRED_MESSAGE)
            return
        }
        if (currentOwner != next.reminderOwner) {
            legacyOffer = null
            openAccount(next.api, preservePhoneLogin = preservePhoneLogin)
            return
        }
        legacyOffer = null
        error = null
        reminderExits = reminderExits.endExitContext()
        accountTransitionRevision.incrementAndGet()
        account = next
        val isStandalone =
            next.api.phone
                ?.binding
                ?.isStandaloneRuntime == true
        if (!preservePhoneLogin && !isStandalone) {
            phonePrefs.edit { remove("setup_local") }
        }
        loginRequests.close()
        loginRequests = LoginRequests(discoveryTransportProvider, resources = resourcesProvider)
        next.api.nativeGateway.activatePhoneAccess(true)
        if (next.api.phone == null) {
            if (!preservePhoneLogin) {
                forgetPhoneLogin()
            }
            if (next.api.termuxEndpoint == null) {
                next.api.identity?.let { store.recordProvider(DashboardServer(next.api.origin), it.provider) }
            }
        }
        ResultInboxStore.get(context, next.storage.key).activate(next)
        PushRelayCoordinator.bind(
            context,
            next,
            isAccountActive = { account === next && next.signedInForReminders() },
        )
        // A cold get() publishes this session only after the constructor has returned.
        CoroutineScope(Dispatchers.IO).launch {
            restoreWeeklyRemindersAfterAccountLoad(context, next)
        }
    }

    fun requestClaim(from: DashboardAccount) {
        if (from.api.termuxEndpoint != null) return
        if (account !== from || !migration.canClaimLegacy(from.storage)) return
        val identity = from.api.identity ?: return
        if (from.api.reminderOwner(from.storage.key) != from.reminderOwner) return
        suspendAccount()
        from.api.deactivate()
        val fresh = createApi(context, from.api.origin)
        api = fresh
        if (fresh.identity == identity) {
            legacyOffer = DashboardAccount(fresh, from.storage, identity.userId)
        } else {
            openAccount(fresh)
        }
    }

    fun deferClaim(from: DashboardAccount) {
        if (legacyOffer !== from) return
        from.storage
            .chatPreferences(context)
            .edit()
            .putBoolean(DEFER_CLAIM, true)
            .apply()
        enter(from)
    }

    suspend fun claim(from: DashboardAccount) {
        if (legacyOffer !== from) return
        if (from.api.reminderOwner(from.storage.key) != from.reminderOwner) return
        try {
            withContext(Dispatchers.IO) { migration.claimLegacy(from.storage) }
            if (legacyOffer === from) {
                val identity = from.api.identity
                if (identity == null) {
                    signOut(from.api, LOGIN_EXPIRED_MESSAGE)
                } else {
                    enter(DashboardAccount(from.api, migration.open(from.api.origin, identity), identity.userId))
                }
            }
        } catch (failure: LocalDataMigrationException) {
            if (legacyOffer === from) error = failure.message ?: "本机旧数据暂时无法认领。"
        }
    }

    fun cancelLogin() {
        api?.cancelLogin()
        error = null
    }

    fun chooseAnother() {
        release()
        store.deselect()
        selected = store.active
        error = null
    }

    fun remove(server: DashboardServer) = forgetLogin(server, removeAddress = true)

    fun signOutSaved(server: DashboardServer) = forgetLogin(server, removeAddress = false)

    private fun forgetLogin(
        server: DashboardServer,
        removeAddress: Boolean,
    ) {
        if (server !in servers) return
        loginRequests.forget(server)
        if (server.isCleartextHttp) {
            // A confirmed private HTTP entry can supply public status but has no TLS Api to deactivate.
            try {
                KeystoreNativeCredentialStore(context, server.originKey).write(null)
                PhoneFolders(context).forgetSite(server.originKey)
                if (removeAddress) store.remove(server)
                error = null
            } catch (_: Exception) {
                error = "无法移除本机记录。请重试。"
            }
            servers = store.servers
            credentialRevision++
            return
        }
        val current = server == selected
        val target =
            try {
                if (current) api ?: createApi(context, server.origin) else secondary.remove(server) ?: createApi(context, server.origin)
            } catch (_: Exception) {
                error = "无法读取此站的登录状态，已保留地址。"
                return
            }
        val signingOut = (account?.takeIf { it.api === target }?.storage?.identity ?: target.photoAccount)?.let(::ReminderExitReview)
        if (switching == server) {
            switchGate.invalidate()
            invalidateTermuxAuth()
            switching = null
        }
        if (current) {
            suspendAccount()
            legacyOffer = null
            api = null
        }
        try {
            clearLoginAndPhoneAccess(target, signingOut, revokeRemote = true)
            if (removeAddress) {
                accountProbeBackoff.clear(server.originKey)
                store.remove(server)
            }
            error = null
        } catch (failure: Exception) {
            if (current) store.deselect()
            val unconfirmed = recordReminderExitFailure(signingOut, failure)
            error =
                when {
                    removeAddress -> "未能确认清除本机登录、手机授权和地址，请核对后重试。"
                    unconfirmed -> null
                    else -> "未能确认清除此站本机登录和手机授权，请核对后重试。"
                }
        } finally {
            target.deactivate()
            selected = store.active
            servers = store.servers
            credentialRevision++
        }
    }

    fun signOut(
        from: Api,
        message: String?,
    ) {
        if (api !== from) return
        val signingOut = (account?.takeIf { it.api === from }?.storage?.identity ?: from.photoAccount)?.let(::ReminderExitReview)
        suspendAccount()
        legacyOffer = null
        try {
            clearLoginAndPhoneAccess(from, signingOut, revokeRemote = message == null)
            error = message
        } catch (failure: Exception) {
            store.deselect()
            selected = store.active
            val unconfirmed = recordReminderExitFailure(signingOut, failure)
            error = if (unconfirmed) message else "未能确认清除本机凭据和手机授权。已关闭此站连接，请在手机存储恢复后重新选择该站并退出。"
        } finally {
            from.deactivate()
            api = null
        }
    }

    private fun clearLoginAndPhoneAccess(
        target: Api,
        exit: ReminderExitReview?,
        revokeRemote: Boolean = false,
    ) {
        // A site can have other offline accounts. Never widen one sign-out to every user there.
        try {
            if (exit != null) {
                try {
                    context.retireMobileProfiles(
                        MobileProfileExit(target.origin.toString(), exit.identity) { true },
                        retainedProfiles = emptyList(),
                        onReminderFailure = { exit.unconfirmed = true },
                    )
                } finally {
                    PhoneFolders(context).retainProfiles(exit.identity, emptyList())
                }
            }
        } finally {
            val dying = if (revokeRemote) target.clearSessionAndCapture() else target.also { it.clearSession() }.let { null }
            if (dying != null) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    target.revokeCapturedSession(dying)
                }
            }
        }
    }

    private fun isExitingStandalone(): Boolean {
        val currentStandalone =
            api
                ?.phone
                ?.binding
                ?.isStandaloneRuntime == true
        val accountStandalone =
            account
                ?.api
                ?.phone
                ?.binding
                ?.isStandaloneRuntime == true
        return currentStandalone || accountStandalone
    }

    private fun runOnMainThread(action: () -> Unit) {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            action()
        } else {
            Handler(mainLooper).post(action)
        }
    }

    private fun suspendAccount(
        continuing: PhoneReminderLogin? = null,
        preservePhoneLogin: Boolean = false,
        stopStandaloneOnExit: Boolean = true,
    ) {
        val exitingStandalone = isExitingStandalone()
        val preserve = shouldPreservePhoneLoginOnExit(preservePhoneLogin, exitingStandalone)
        val effectiveContinuing = if (preserve) phoneReminderLogin else continuing
        if (exitingStandalone && stopStandaloneOnExit) {
            StandaloneRuntimeLaunchers.current()?.stopActive(context)
        }
        reminderExits = reminderExits.endExitContext()
        accountTransitionRevision.incrementAndGet()
        credentialRevision++
        if (!preserve && (account?.api?.phone != null || (phoneReminderLogin != null && phoneReminderLogin !== effectiveContinuing))) {
            forgetPhoneLogin()
        }
        pendingPhoneStartupHandoff = null
        phoneStartupBots = null
        switchGate.invalidate()
        invalidateTermuxAuth()
        companionTermuxLaunchResult = null
        switching = null
        val retired = secondary.values.toList()
        secondary.clear()
        retired.forEach { it.deactivate() }
        val previous = account ?: return
        loginRequests.close()
        loginRequests = LoginRequests(discoveryTransportProvider, resources = resourcesProvider)
        previous.api.nativeGateway.activatePhoneAccess(false)
        previous.lockViews()
        ComposerDraftStore(context, previous.storage).pauseUnauthorizedQueues(emptySet())
        account = null
        PromptNoticeSessionRegistry.clear()
        PromptNotifications(context).clearOrphans()
        MobileReminderNotifications.hide(context)
        PhoneAssist.stop()
        ListeningQueue.deactivate(previous.storage.key)
        ListeningVoiceSettings.release(context, previous.storage.key)
        ResultInboxStore.get(context, previous.storage.key).deactivate()
    }

    private fun release(
        continuing: PhoneReminderLogin? = null,
        preservePhoneLogin: Boolean = false,
        stopStandaloneOnExit: Boolean = true,
    ) {
        val exitingStandalone = isExitingStandalone()
        val preserve = shouldPreservePhoneLoginOnExit(preservePhoneLogin, exitingStandalone)
        val effectiveContinuing = if (preserve) phoneReminderLogin else continuing
        api?.let { current ->
            accountProbeBackoff.preserveFrom(current.origin.toString(), current, null)
        }
        if (exitingStandalone && stopStandaloneOnExit) {
            StandaloneRuntimeLaunchers.current()?.stopActive(context)
        }
        suspendAccount(effectiveContinuing, preserve, stopStandaloneOnExit = stopStandaloneOnExit)
        accountTransitionRevision.incrementAndGet()
        legacyOffer = null
        api?.deactivate()
        api = null
    }

    companion object {
        internal const val SWITCH_CANCELLED = "切换已取消。"
        private const val DEFER_CLAIM = "dashboard_defer_legacy_claim"
        private const val TERMUX_LOCAL_SETUP_USER = "local-setup"

        @Volatile private var instance: DashboardSessions? = null

        /** The reminders lock must never wait on get(), which may itself be retiring an expired login. */
        val publishedReminderAccount: DashboardAccount? get() = instance?.account

        fun publishedPhoneReminderLogin(): PhoneReminderLogin? = instance?.livePhoneReminderLogin()

        val pendingReminderExits: ReminderExitReviews? get() = instance?.reminderExits

        /** Worker callbacks may observe a live session but must never create one. */
        @Synchronized
        fun currentAccount(): DashboardAccount? = instance?.account

        @Synchronized
        fun get(context: Context): DashboardSessions =
            instance ?: DashboardSessions(context.applicationContext).also {
                instance = it
                it.handoffNotifications.observe()
            }
    }
}

internal data class DashboardSwitchOutcome(
    val error: String?,
    val credentialRevisionBeforeOwnClear: Int? = null,
    val credentialRevisionAfterOwnClear: Int? = null,
)
