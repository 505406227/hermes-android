package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class RelayOffer(
    val account: DashboardAccount,
    val profile: String,
    val target: RelayTarget,
    val auth: Long,
    val grant: PhoneProfileAccess,
) {
    val scope = relayScope(account.storage.identity, profile, target.install)

    fun valid(context: Context) =
        grant.current &&
            account.signedInForReminders() &&
            account.api.nativeGateway.authenticationGeneration == auth &&
            DashboardSessions.get(context).account === account &&
            account.permitsNotice(context, profile)
}

/** A waiting session alone is never proof of an open question. */
internal fun relayWaiting(
    snapshot: JSONObject,
    session: String,
): Boolean {
    val sessions = snapshot.optJSONArray("sessions") ?: return false
    var matched = false
    for (i in 0 until sessions.length()) {
        val entry = sessions.optJSONObject(i) ?: return false
        if (entry.opt("id") != session && entry.opt("session_key") != session) continue
        if (matched || entry.opt("status") != "waiting") return false
        matched = true
    }
    return matched
}

/** The connector persists an otherwise unaddressable cron or push delivery
 * as its own transcript. It can be viewed but never unlocks a reply route. */
internal fun RelayEvent.accepts(info: SessionInfo): Boolean =
    info.id == session &&
        !info.archived &&
        (isVerifiedDirectSource(info.source) || kind == "delivery" && info.source in setOf("cron", "push"))

internal suspend fun RelayOffer.review(
    context: Context,
    item: RelayItem,
    order: RelayResultOrder? = null,
    valid: () -> Boolean,
): RelaySubjects? {
    val api = account.api
    val event = item.event
    val inbox = ResultInboxStore.get(context, account.storage.key)

    fun allowed() =
        this@review.valid(context) &&
            valid() &&
            item.until > System.currentTimeMillis() / 1000L &&
            relayFlags(context, account).allows(event) &&
            inbox.permitsRelay(account, profile, event.session)

    if (!allowed()) return null
    val (info, lastReadAt) = api.relaySession(profile, event.session)
    if (!allowed() || !event.accepts(info)) return null

    fun stamp(subject: String) = relayStamp(scope, event.session, subject)
    if (event.kind == "approval") {
        val ids =
            try {
                api.nativeGateway.pendingApprovalIds(profile, event.session, auth) { check(allowed()) }
            } catch (error: NativeGatewayRpcException) {
                if (error.reason != "not_found") throw error
                emptyList()
            }
        return RelaySubjects(info, ids.map { stamp("approval:$it") }).takeIf { allowed() }
    }
    if (event.kind == "clarify" || event.kind == "input") {
        val viewer = RelayQuestions.open(account, profile, event.session)
        if (!allowed() || (viewer?.size ?: 0) > 48) return null
        val sections = api.nativeGateway.pendingRequestSections(profile, event, auth, viewer) { check(allowed()) } ?: return null
        if (!allowed() || viewer != RelayQuestions.open(account, profile, event.session) || !allowed()) return null
        return RelaySubjects(info, sections.map(::stamp))
    }
    // Failures use the separate verified local turn-result path.
    if (event.kind != "reply" && event.kind != "delivery") return null
    val ordering = order ?: RelayResultOrder()
    val rows =
        ordering.answers(event) { anchor ->
            api.relayRows(anchor, profile, onComplete = { ordering.checkHistory(event.session, info.messageCount, it) }) {
                check(allowed())
            }
        }
    if (!allowed() || rows.isEmpty()) return null
    val subjects = rows.associateBy { stamp("row:${it.id}") }
    val seen = subjects.filterValues { row -> lastReadAt != null && lastReadAt >= row.at }.keys
    return RelaySubjects(info, subjects.keys.toList(), seen, subjects)
}

/** A broken transcript belongs to one hint. Keep its receipt untouched and
 * retry it later without starving unrelated sessions or local group results. */
internal suspend fun reviewRelayItems(
    pending: Map<RelayItem, Boolean>,
    discard: (RelayItem) -> Unit,
    deliver: suspend (RelayItem, Boolean) -> Unit,
): Boolean {
    var complete = true
    for ((item, claimable) in pending.entries.sortedByDescending { it.key.event.sequence }) {
        currentCoroutineContext().ensureActive()
        try {
            deliver(item, claimable)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RelayProblem) {
            when {
                failure.status == 410 -> discard(item)
                failure.status == 409 && failure.reason in setOf("mismatch", "result_changed") -> complete = false
                else -> throw failure
            }
        } catch (error: ApiException) {
            when (error.httpCode) {
                401 -> throw error
                403, 404 -> discard(item)
                else -> complete = false
            }
        } catch (_: Exception) {
            complete = false
        }
    }
    return complete
}

internal object PushRelayCoordinator {
    // Jobs, a manual refresh and an FID callback may arrive together. Retirement
    // is deliberately independent of this lock, including during a blocked POST.
    private val syncLock = Mutex()

    suspend fun probe(
        context: Context,
        account: DashboardAccount,
        profile: String,
    ): RelayOffer {
        require(account.api.phone == null)
        val gateway = account.api.nativeGateway
        val auth = gateway.authenticationGeneration
        val previous = gateway.phoneProfileAccess(profile)

        fun guard() {
            check(account.signedInForReminders() && account === DashboardSessions.get(context).account)
            check(gateway.authenticationGeneration == auth && previous.current)
        }
        guard()
        val identity = requireNotNull(account.api.identity)
        check(
            account.api.capabilities
                .accountInfo()
                ?.subject == identity.userId,
        )
        guard()
        check(profile in gateway.profileDirectory().profiles)
        guard()
        val target = account.api.mobileConnector(profile, ::guard).pushTarget()
        val offer = RelayOffer(account, profile, target, auth, previous)
        check(offer.valid(context))
        return offer
    }

    suspend fun enroll(
        context: Context,
        approved: RelayOffer,
        code: String,
    ): RelayRegistration =
        syncLock.withLock {
            val profile = approved.profile
            val account = approved.account
            val store = PushRelayStore(context)
            require(relayCode.matches(code))
            check(approved.valid(context))
            val fresh = probe(context, account, profile)
            check(fresh.target == approved.target && approved.valid(context))
            val flags = relayFlags(context, account)
            check(flags.any && store.enabled(account, profile) == null)
            val pending = RelayRegistration(relayNonce(), profile, approved.scope, approved.target, flags)
            var reserved = false
            var dispatched = false
            try {
                val secret = withContext(Dispatchers.IO) { RelayKeys.token(pending, create = true) }
                check(approved.valid(context) && store.reserve(pending))
                reserved = true
                val relay =
                    PushRelay(pending, secret, {
                        check(store.current(pending) && approved.valid(context))
                        check(relayFlags(context, account) == flags)
                    }, services = account.api.services)
                dispatched = true
                relay.enroll(code)
                currentCoroutineContext().ensureActive()
                check(approved.valid(context) && relayFlags(context, account) == flags)
                val active = store.activate(pending)
                check(RelayJobs.arm(context))
                RelayJobs.request(context)
                active
            } catch (failure: Exception) {
                if (!reserved) {
                    runCatching { RelayKeys.forget(pending) }
                    throw failure
                }
                val withdrawal = store.retire(pending.device)
                if (withdrawal != null &&
                    (!dispatched || (failure is RelayProblem && (!failure.dispatched || failure.status in setOf(400, 401, 409))))
                ) {
                    store.forget(withdrawal)
                    runCatching { RelayKeys.forget(withdrawal) }
                }
                RelayJobs.request(context)
                throw failure
            }
        }

    private suspend fun client(
        context: Context,
        store: PushRelayStore,
        entry: RelayRegistration,
        offer: RelayOffer,
    ): PushRelay {
        check(entry.target == offer.target && entry.scope == offer.scope)
        val secret = withContext(Dispatchers.IO) { RelayKeys.token(entry) }
        return PushRelay(entry, secret, {
            check(offer.valid(context) && store.current(entry))
        }, services = offer.account.api.services)
    }

    suspend fun firebaseOptions(
        context: Context,
        account: DashboardAccount,
        entry: RelayRegistration,
    ): RelayFirebase {
        val offer = probe(context, account, entry.profile)
        return client(context, PushRelayStore(context), entry, offer).firebase(context.packageName)
    }

    suspend fun reviewTap(
        context: Context,
        account: DashboardAccount,
        entry: RelayRegistration,
        item: RelayItem,
        valid: () -> Boolean,
    ): SessionInfo? {
        val offer = probe(context, account, entry.profile)
        if (!valid()) return null
        val relay = client(context, PushRelayStore(context), entry, offer)
        var after = 0L
        do {
            val page = relay.sync(after)
            if (!valid()) return null
            val permission = page.events[item.event]
            if (permission != null) {
                if (permission != RelayDisposition.Mine) return null
                val stamp = item.stamp ?: return null
                val reviewed = offer.review(context, item, valid = valid) ?: return null
                return reviewed.info.takeIf { stamp in reviewed.stamps && stamp !in reviewed.read }
            }
            after = page.after
        } while (after != 0L && after < item.event.sequence)
        return null
    }

    suspend fun enableFirebase(
        context: Context,
        account: DashboardAccount,
        entry: RelayRegistration,
        approved: RelayFirebase,
    ) {
        val store = PushRelayStore(context)
        val updated =
            syncLock.withLock {
                check(store.current(entry) && entry.stage == RelayStage.Active && entry.flags.any)
                check(!RelayFirebaseClient.cleanupPending(context))
                check(firebaseOptions(context, account, entry) == approved)
                check(store.all().mapNotNull { it.firebase }.all { it == approved })
                store.update(entry, firebase = approved)
            }
        RelayFirebaseClient.register(context, updated)
    }

    fun disableFirebase(
        context: Context,
        entry: RelayRegistration,
    ) {
        val store = PushRelayStore(context)
        store.update(entry, firebase = null)
        RelayFirebaseClient.releaseIfUnused(context, entry.firebase)
        RelayJobs.request(context)
    }

    fun retire(
        context: Context,
        entry: RelayRegistration,
    ) {
        val store = PushRelayStore(context)
        val current = store.all().singleOrNull { it.device == entry.device } ?: return
        store.retire(entry.device)
        RelayFirebaseClient.releaseIfUnused(context, current.firebase)
        RelayJobs.request(context)
    }

    private fun retireAfterProbe(
        context: Context,
        store: PushRelayStore,
        entry: RelayRegistration,
    ) {
        if (store.retire(entry) != null) RelayFirebaseClient.releaseIfUnused(context, entry.firebase)
        RelayJobs.request(context)
    }

    /** Session retirement and narrowing apply immediately even if the user
     * restores the original Bot before the next normal refresh. */
    fun bind(
        context: Context,
        account: DashboardAccount,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        storeProvider: (Context) -> PushRelayStore = ::PushRelayStore,
        retainNotifications: (Context, Set<String>) -> Unit = RelayNotifications::retain,
        armJobs: (Context) -> Boolean = RelayJobs::arm,
        requestJobs: (Context) -> Unit = { RelayJobs.request(it) },
        isAccountActive: () -> Boolean = {
            DashboardSessions.currentAccount() === account && account.signedInForReminders()
        },
    ) {
        val app = context.applicationContext
        val detached = AtomicBoolean(false)
        val lifecycleLock = Any()
        val startupJobRef = AtomicReference<Job?>(null)

        fun narrow(allowed: Set<String>) {
            val store = storeProvider(app)
            for (entry in store.all()) {
                if (entry.belongsTo(account) && entry.stage != RelayStage.Retiring && entry.profile !in allowed) {
                    retire(app, entry)
                }
            }
        }

        val detach = account.api.nativeGateway.observeRestrictions(::narrow)
        account.attachView {
            detached.set(true)
            detach()
            startupJobRef.getAndSet(null)?.cancel()
            CoroutineScope(ioDispatcher).launch {
                try {
                    try {
                        narrow(emptySet())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Fail-closed; still sweep notifications below when safe.
                    }
                    synchronized(lifecycleLock) {
                        val current = DashboardSessions.currentAccount()
                        if (current == null || current === account) {
                            retainNotifications(app, emptySet())
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Fail-closed if notification clearing fails off the UI thread.
                }
            }
        }

        fun stillActive() = !detached.get() && isAccountActive()

        val startupJob =
            CoroutineScope(ioDispatcher).launch {
                try {
                    if (!stillActive()) return@launch
                    val store = storeProvider(app)
                    val records = store.all()
                    if (records.isEmpty() || !stillActive()) return@launch
                    val tokens =
                        records
                            .filter { it.belongsTo(account) && it.stage == RelayStage.Active && store.current(it) }
                            .flatMap { store.items(it.device) }
                            .filter { !it.read && it.attempt != null && it.until > now() }
                            .mapNotNullTo(mutableSetOf()) { it.token }
                    val hasPendingNonActive = records.any { it.stage != RelayStage.Active }
                    synchronized(lifecycleLock) {
                        if (!stillActive()) return@launch
                        retainNotifications(app, tokens)
                        if (!stillActive()) return@launch
                        armJobs(app)
                        if (hasPendingNonActive && stillActive()) requestJobs(app)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Fail-closed if relay storage or scheduling is unavailable off the UI thread.
                }
            }
        if (!startupJobRef.compareAndSet(null, startupJob) || detached.get()) {
            startupJob.cancel()
        }
    }

    fun refreshFlags(
        context: Context,
        account: DashboardAccount,
    ) {
        val store = PushRelayStore(context)
        val registrations = store.all().filter { it.belongsTo(account) && it.stage == RelayStage.Active }
        if (registrations.isEmpty()) return
        val flags = relayFlags(context, account)
        for (entry in registrations) {
            if (entry.flags != flags && store.current(entry)) runCatching { store.update(entry, flags) }
        }
        RelayJobs.request(context)
    }

    private val sharedWithdrawServices = ServiceAvailability()

    private suspend fun withdraw(
        store: PushRelayStore,
        entry: RelayRegistration,
        services: ServiceAvailability = sharedWithdrawServices,
    ) {
        val credential = withContext(Dispatchers.IO) { RelayKeys.token(entry) }
        val relay = PushRelay(entry, credential, { check(store.current(entry)) }, services = services)
        relay.retire()
        if (store.forget(entry)) {
            withContext(Dispatchers.IO) { runCatching { RelayKeys.forget(entry) } }
        }
    }

    internal data class SyncOutcome(
        val complete: Boolean,
        val retryAfterMs: Long? = null,
    )

    suspend fun sync(context: Context): Boolean = syncDetailed(context).complete

    internal suspend fun syncDetailed(context: Context): SyncOutcome =
        syncLock.withLock {
            val app = context.applicationContext
            val store = PushRelayStore(app)
            val sessions = withContext(Dispatchers.Main.immediate) { DashboardSessions.get(app) }
            var complete = true
            var maxRetryAfterMs: Long? = null
            for (device in store.all().map { it.device }) {
                currentCoroutineContext().ensureActive()
                // A flag change or token rotation while another Bot's HTTP
                // call was suspended is a new grant, not a revocation.
                val registration = store.latest(device) ?: continue
                val active = sessions.account
                val withdrawServices =
                    if (active != null && registration.belongsTo(active)) active.api.services else sharedWithdrawServices
                try {
                    if (registration.stage == RelayStage.Retiring) {
                        withdraw(store, registration, withdrawServices)
                    } else if (registration.stage != RelayStage.Active ||
                        active == null ||
                        !registration.belongsTo(active) ||
                        !store.current(registration)
                    ) {
                        val closing = store.retire(registration)
                        if (closing != null) {
                            RelayFirebaseClient.releaseIfUnused(app, registration.firebase)
                            withdraw(store, closing, withdrawServices)
                        } else {
                            complete = false
                        }
                    } else {
                        if (!syncDevice(app, store, registration, active)) complete = false
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: RelayProblem) {
                    failure.retryAfterMs?.takeIf { it > 0L }?.let { wait ->
                        maxRetryAfterMs = maxOf(maxRetryAfterMs ?: 0L, wait)
                    }
                    if (failure.status == 403 && failure.reason == "revoked") {
                        val retired = store.retire(registration)
                        if (retired != null && store.forget(retired)) {
                            runCatching { RelayKeys.forget(retired) }
                            RelayFirebaseClient.releaseIfUnused(app, registration.firebase)
                        } else {
                            complete = false
                        }
                    } else if (failure.status == 409 && failure.reason == "firebase_unavailable" && store.current(registration)) {
                        disableFirebase(app, registration)
                        complete = false
                    } else {
                        complete = false
                    }
                } catch (failure: ApiException) {
                    if (failure.httpCode == 401 || failure.httpCode == 403) retireAfterProbe(app, store, registration)
                    complete = false
                } catch (_: Exception) {
                    complete = false
                }
            }
            RelayJobs.arm(app)
            SyncOutcome(complete = complete, retryAfterMs = maxRetryAfterMs)
        }

    private suspend fun syncDevice(
        context: Context,
        store: PushRelayStore,
        original: RelayRegistration,
        account: DashboardAccount,
    ): Boolean {
        store.prune(original.device, now())
        val flags = relayFlags(context, account)
        val entry = store.update(original, flags)
        val offer = probe(context, account, original.profile)
        if (entry.target != offer.target) {
            retireAfterProbe(context, store, entry)
            return true
        }
        val relay = client(context, store, entry, offer)
        val first =
            try {
                syncFirst(store, relay, entry) { RelayNotifications.active(context, it) }
            } catch (failure: RelayProblem) {
                if (failure.status != 409 || failure.reason != "invalid_fid" || entry.fid == null) throw failure
                store.update(entry, fid = null)
                RelayJobs.request(context)
                return false
            }
        val review = linkedMapOf<RelayItem, Boolean>()
        val since = if (entry.flags.results) store.resultsSince(entry) / 1000.0 else 0.0
        val order = RelayResultOrder(since)
        for (page in settledRelayPages(first, relay::sync)) {
            order.add(page)
            review.putAll(store.reviews(entry, page, now()))
        }
        val complete =
            reviewRelayItems(review, store::discard) { item, claimable ->
                deliver(context, store, entry, offer, relay, item, claimable, order)
            }
        syncLocalResults(context, store, offer, entry, relay)
        val done = store.markSynced(entry)
        val desired = relayFlags(context, account)
        if (done.flags != desired) {
            val next = store.update(done, desired)
            if (next.flags == desired) {
                // The first sync committed a disabled revision while the
                // setting was turned back on offline. Start from a new boundary.
                val current = client(context, store, next, offer)
                current.sync()
                store.markSynced(next)
            }
        }
        return complete && !order.incomplete
    }

    internal suspend fun syncFirst(
        store: PushRelayStore,
        relay: PushRelay,
        entry: RelayRegistration,
        activeNotification: (String) -> Boolean = { false },
    ): RelayPage {
        // A changed device revision must reach the server before queued
        // receipts. Otherwise every receipt would be rejected as stale.
        val first = relay.sync()
        for (saved in store.items(entry.device)) {
            val item =
                if (!saved.read && !saved.posted && saved.token != null && activeNotification(saved.token)) {
                    store.confirmPublished(entry, saved) ?: continue
                } else {
                    saved
                }
            try {
                if (item.posted && !item.confirmed) {
                    relay.posted(item.event, requireNotNull(item.attempt))
                    store.posted(item)
                }
                if (item.read) relay.read(item.event)
            } catch (failure: RelayProblem) {
                if (failure.status != 410 && !(failure.status == 409 && failure.reason == "mismatch")) throw failure
                store.discard(item)
            }
        }
        return first
    }

    private suspend fun deliver(
        context: Context,
        store: PushRelayStore,
        entry: RelayRegistration,
        offer: RelayOffer,
        relay: PushRelay,
        item: RelayItem,
        claimable: Boolean,
        order: RelayResultOrder,
    ) {
        fun valid() = offer.valid(context) && store.visible(entry, item) && item.until > now()

        val reviewed = offer.review(context, item, order, ::valid) ?: return
        if (!valid()) return
        val candidates = if (item.event.prompt) reviewed.stamps else order.candidates(item, reviewed.answers)
        if (!item.event.prompt && candidates.isEmpty()) return
        val stamp =
            when (val match = relay.bind(item.event, candidates, order.through(item.event))) {
                RelayBinding.Deferred -> return
                RelayBinding.Retired -> {
                    store.discard(item)
                    return
                }
                is RelayBinding.Bound -> match.stamp
            }
        if (!item.event.prompt) order.assigned(item.event, stamp)
        val bound = store.bind(entry, item, stamp, now(), stamp in reviewed.read) ?: return
        if (bound.read) {
            relay.read(item.event)
            return
        }
        if (!claimable || !offer.valid(context)) return
        if (RelayReading.visible(entry, item.event.session)) return
        val claiming = store.beginClaim(entry, bound) ?: return
        val attempt = requireNotNull(claiming.attempt)
        if (!relay.claim(item.event, attempt, stamp) || !offer.valid(context)) return
        if (item.event.prompt) {
            val current = offer.review(context, claiming) { store.visible(entry, claiming) } ?: return
            if (stamp !in current.stamps) {
                if (relay.bind(item.event, current.stamps) == RelayBinding.Retired) store.discard(claiming)
                return
            }
        }
        val posted =
            store.publish(entry, claiming) { reserved ->
                offer.valid(context) &&
                    relayFlags(context, offer.account).allows(item.event) &&
                    !RelayReading.visible(entry, item.event.session) &&
                    RelayNotifications.post(context, reserved)
            } ?: return
        relay.posted(posted.event, attempt)
        store.posted(posted)
    }

    private fun now() = System.currentTimeMillis() / 1_000L
}
