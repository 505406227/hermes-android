package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal val relayDigest = Regex("[0-9a-f]{64}")
internal val relayId = Regex("[0-9a-f]{32}")
internal val relayCode = Regex("[a-zA-Z0-9_-]{43}")
internal val relayFid = Regex("[a-zA-Z0-9_-]{22}")
internal val relaySession = Regex("[A-Za-z0-9_-][A-Za-z0-9_.:-]{0,255}")

internal fun relayNonce(): String = UUID.randomUUID().toString().replace("-", "")

internal data class RelayTarget(
    val install: String,
    val url: HttpUrl,
) {
    init {
        require(relayDigest.matches(install) && url.isHttps)
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        require(url.encodedPath.matches(Regex("/[a-zA-Z0-9_./-]*")) && url.encodedPath.length <= 1024)
    }

    override fun toString() = "RelayTarget(redacted)"

    companion object {
        fun fromPairing(info: JSONObject): RelayTarget {
            val configuration = parseServerPushConfiguration(info)
            require(configuration != ServerPushConfiguration.Incomplete && configuration != ServerPushConfiguration.Missing)
            val raw = info.getString("relay_url")
            require('\\' !in raw)
            return RelayTarget(info.getString("install_id"), raw.toHttpUrl())
        }
    }
}

internal data class RelayFirebase(
    val project: String,
    val application: String,
    val key: String,
    val packageName: String,
) {
    init {
        require(Regex("[a-z][a-z0-9-]{4,28}[a-z0-9]").matches(project))
        require(Regex("1:[0-9]{4,24}:android:[0-9a-f]{12,64}").matches(application))
        require(Regex("AIza[A-Za-z0-9_-]{35}").matches(key))
        require(packageName in setOf("app.hermes.android", "app.hermes.android.debug", "app.hermes.android.preview"))
    }

    override fun toString() = "RelayFirebase(redacted)"

    fun json(): JSONObject =
        JSONObject()
            .put("project", project)
            .put("application", application)
            .put("key", key)
            .put("package", packageName)

    companion object {
        fun read(value: JSONObject): RelayFirebase {
            require(value.length() == 4)
            return RelayFirebase(
                value.nativeText("project"),
                value.nativeText("application"),
                value.nativeText("key"),
                value.nativeText("package"),
            )
        }
    }
}

internal enum class RelayStage { Enrolling, Active, Retiring }

internal data class RelayFlags(
    val results: Boolean,
    val requests: Boolean,
) {
    val any get() = results || requests

    fun allows(event: RelayEvent) = if (event.prompt) requests else results
}

/** The scope is specific to a login provider, origin, user, Bot and connector
 * installation. The relay does not need any of the underlying account fields. */
internal fun relayScope(
    identity: String,
    profile: String,
    install: String,
) = phoneTextDigest("hermes-notices-v1\u0000$identity\u0000$profile\u0000$install")

internal data class RelayRegistration(
    val device: String,
    val profile: String,
    val scope: String,
    val target: RelayTarget,
    val flags: RelayFlags,
    val stage: RelayStage = RelayStage.Enrolling,
    val revision: Long = 1,
    val synced: Long = 0,
    val firebase: RelayFirebase? = null,
    val fid: String? = null,
    val lastCheck: Long = 0,
    val lastPost: Long = 0,
) {
    init {
        require(relayId.matches(device) && relayDigest.matches(scope))
        require(nativeProfileName.matches(profile) && profile !in setOf("all", "current"))
        require(revision in 1..9_007_199_254_740_991L && synced in 0..revision)
        require(fid == null || firebase != null && relayFid.matches(fid))
    }

    fun belongsTo(account: DashboardAccount) = scope == relayScope(account.storage.identity, profile, target.install)

    override fun toString() = "RelayRegistration(redacted)"
}

internal enum class RelayDisposition { Ready, Mine, Other, Read }

internal data class RelayEvent(
    val id: String,
    val session: String,
    val kind: String,
    val sequence: Long,
    val created: Long,
    val expires: Long,
) {
    val prompt get() = kind in setOf("approval", "clarify", "input")

    init {
        require(relayDigest.matches(id) && relaySession.matches(session))
        require(prompt || kind in setOf("reply", "turn_error", "delivery"))
        require(sequence > 0 && created > 0 && expires > created)
        require(expires - created <= if (prompt) 1800L else 86400L)
    }

    override fun toString() = "RelayEvent(redacted)"

    companion object {
        fun read(row: JSONObject): RelayEvent =
            RelayEvent(
                row.nativeText("event"),
                row.nativeText("session"),
                row.nativeText("kind"),
                requireNotNull(row.nativeInteger("seq")),
                requireNotNull(row.nativeInteger("at")),
                requireNotNull(row.nativeInteger("expires")),
            )
    }
}

internal class RelayPage(
    val serverTime: Long,
    val after: Long,
    val events: Map<RelayEvent, RelayDisposition>,
    val associations: Map<RelayEvent, RelayAssociation> = emptyMap(),
)

/** Only available during this authenticated sync. Neither value is a
 * connector event ID or a digest of the answer text. */
internal class RelayAssociation(
    val alias: String,
    val binding: String?,
)

internal class RelayProblem(
    val status: Int,
    val reason: String,
    val retryAfterMs: Long? = null,
    val dispatched: Boolean = true,
) : IOException("Notification relay refused a request")

internal class PushRelay(
    private val registration: RelayRegistration,
    private val credential: String,
    private val guard: () -> Unit,
    private val http: OkHttpClient = isolatedHttp,
    private val services: ServiceAvailability = ServiceAvailability(),
) {
    // Host/profile-level target strictly for explicit server 429/503 Retry-After (excludes revision & op).
    private fun rateLimitTarget(): ServiceTarget =
        ServiceTarget(
            ServiceId.RELAY_CONTROL,
            ServiceAction.POST,
            ServicePath.PHONE,
            ServiceScope.of(registration.target.url.host),
            ServiceScope.of(registration.profile),
        )

    // Per-operation/event target isolates enrollment 401 and single-event 410 from sibling ops.
    private fun opTarget(
        operation: String,
        event: String?,
    ): ServiceTarget =
        ServiceTarget(
            ServiceId.RELAY_CONTROL,
            ServiceAction.POST,
            ServicePath.PHONE,
            ServiceScope.of(registration.target.url.host, registration.revision.toString(), event),
            ServiceScope.of(registration.profile),
            ServiceScope.of(operation),
        )

    private fun identity(): JSONObject =
        JSONObject()
            .put("v", 1)
            .put("install", registration.target.install)
            .put("scope", registration.scope)
            .put("device", registration.device)
            .put("revision", registration.revision)

    private fun JSONObject.withFlags(): JSONObject = put("results", registration.flags.results).put("requests", registration.flags.requests)

    private suspend fun call(
        operation: String,
        expected: Int,
        token: String = credential,
        omittingRejectedKey: Boolean = false,
        fields: JSONObject.() -> Unit = {},
    ): JSONObject {
        guard()
        require(relayCode.matches(token))
        val request = identity().apply(fields)
        val action = if (operation == "result") "result." + request.nativeText("action") else operation
        val target = opTarget(action, request.opt("event") as? String)
        val serverTarget = rateLimitTarget()
        // Shared explicit server 429/503 Retry-After gate across all non-retire relay operations.
        if (operation != "retire" && services.isServerDelayed(serverTarget)) {
            val state = services.state(serverTarget)
            throw RelayProblem(
                status = if (state.issue == ServiceIssue.RATE_LIMITED) 429 else 503,
                reason = if (state.issue == ServiceIssue.RATE_LIMITED) "rate_limited" else "deferred",
                retryAfterMs = services.remainingRetryAfterMs(serverTarget),
                dispatched = false,
            )
        }
        // Per-operation gate applies to sync only (preserving omittingRejectedKey 400 retry).
        if (operation == "sync" && !services.mayRead(target)) {
            val state = services.state(target)
            if (!omittingRejectedKey || state.issue != ServiceIssue.REJECTED) {
                throw RelayProblem(
                    status = if (state.issue == ServiceIssue.RATE_LIMITED) 429 else 503,
                    reason = if (state.issue == ServiceIssue.RATE_LIMITED) "rate_limited" else "deferred",
                    retryAfterMs = services.remainingRetryAfterMs(target),
                    dispatched = false,
                )
            }
        }
        val payload = request.toString().encodeToByteArray()
        val url =
            registration.target.url
                .newBuilder()
                .addPathSegment("v1")
                .addPathSegment(operation)
                .build()
        val callerContext = currentCoroutineContext()
        val permission =
            NativeWriteGuard {
                callerContext.ensureActive()
                guard()
            }
        val outbound =
            Request
                .Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .post(OneShotRequestBody(payload, "application/json".toMediaType()))
                .tag(NativeWriteGuard::class.java, permission)
                .build()
        val response =
            http.observing(services, target).newCall(outbound).awaitResponse { res ->
                permission.verify()
                require(res.request.url == url)
                val result =
                    if (res.code == 429 || res.code == 503) {
                        services.begin(serverTarget).httpFailure(res)
                        val retryMs = retryAfterMillis(res.header("Retry-After"), res.header("Date"))
                        val reason =
                            runCatching {
                                val errorBody = res.readCapabilityJson() as JSONObject
                                require(errorBody.length() == 1)
                                errorBody.nativeText("error").takeIf(String::isNotBlank)
                            }.getOrNull() ?: if (res.code == 429) "rate_limited" else "service_unavailable"
                        throw RelayProblem(res.code, reason, retryMs)
                    } else {
                        res.readCapabilityJson() as JSONObject
                    }
                if (res.code != 200) {
                    require(result.length() == 1)
                    throw RelayProblem(res.code, result.nativeText("error"))
                }
                result
            }
        guard()
        require(response.length() == 7 + expected && response.nativeText("op") == operation)
        require(response.nativeInteger("v") == 1L && response.nativeInteger("revision") == registration.revision)
        require(response.opt("install") == registration.target.install && response.opt("scope") == registration.scope)
        require(response.opt("device") == registration.device && requireNotNull(response.nativeInteger("now")) > 0)
        return response
    }

    suspend fun enroll(code: String) {
        require(registration.stage == RelayStage.Enrolling && registration.flags.any)
        val response =
            call("enroll", 1, code) {
                withFlags()
                put("proof", phoneTextDigest(credential))
            }
        require(response.opt("status") == "registered")
    }

    private var requestAssociations = true

    private suspend fun syncPage(
        after: Long,
        omittingRejectedKey: Boolean = false,
    ) = call("sync", 3, omittingRejectedKey = omittingRejectedKey) {
        withFlags()
        put("fid", registration.fid ?: JSONObject.NULL)
        put("after", after)
        if (requestAssociations) put("associations", true)
    }

    suspend fun sync(after: Long = 0): RelayPage {
        val response =
            try {
                syncPage(after)
            } catch (failure: RelayProblem) {
                // Older ledgers reject additional keys before changing state.
                // Retry the original read only after that explicit rejection.
                if (!requestAssociations || failure.status != 400 || failure.reason != "invalid") throw failure
                requestAssociations = false
                syncPage(after, omittingRejectedKey = true)
            }
        val now = requireNotNull(response.nativeInteger("now"))
        require(requireNotNull(response.nativeInteger("expires")) - now in 1..2_592_000L)
        val next = requireNotNull(response.nativeInteger("after"))
        require(next == 0L || next > after)
        val rows = response.getJSONArray("events")
        require(rows.length() <= 48)
        val identities = mutableSetOf<String>()
        val events = linkedMapOf<RelayEvent, RelayDisposition>()
        val associations = linkedMapOf<RelayEvent, RelayAssociation>()
        var previous = after
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val event = RelayEvent.read(row)
            if (requestAssociations && row.has("alias")) {
                require(row.length() == 9 && event.kind in setOf("reply", "delivery"))
                val alias = row.nativeText("alias")
                val binding = row.get("binding").let { if (it === JSONObject.NULL) null else it as String }
                require(relayDigest.matches(alias) && (binding == null || relayDigest.matches(binding)))
                associations[event] = RelayAssociation(alias, binding)
            } else {
                require(row.length() == 7)
            }
            require(event.sequence > previous && (next == 0L || event.sequence <= next))
            require(event.created <= now && event.expires > now)
            require(identities.add(event.id) && registration.flags.allows(event))
            previous = event.sequence
            events[event] = RelayDisposition.entries.single { it.name.lowercase() == row.opt("state") }
        }
        return RelayPage(now, next, events, associations)
    }

    suspend fun firebase(packageName: String): RelayFirebase {
        val response = call("firebase", 1) { put("package", packageName) }
        val config = RelayFirebase.read(response.getJSONObject("firebase"))
        require(config.packageName == packageName)
        return config
    }

    suspend fun bind(
        event: RelayEvent,
        candidates: List<String>,
        through: Long? = null,
    ): RelayBinding {
        require(candidates.size <= 48 && candidates.distinct().size == candidates.size)
        require(candidates.all(relayDigest::matches))
        require(through == null || (!event.prompt && through in event.sequence..9_007_199_254_740_991L))
        val response =
            call("bind", 3) {
                put("event", event.id)
                put("candidates", JSONArray(candidates))
                if (through != null) put("through", through)
            }
        require(response.opt("event") == event.id)
        val stamp = response.get("stamp")
        return when (response.get("status")) {
            "bound" -> RelayBinding.Bound((stamp as String).also { require(it in candidates) })
            "retired" -> RelayBinding.Retired.also { require(stamp === JSONObject.NULL) }
            "deferred" -> RelayBinding.Deferred.also { require(stamp === JSONObject.NULL) }
            else -> error("Unexpected binding")
        }
    }

    suspend fun claim(
        event: RelayEvent,
        attempt: String,
        stamp: String,
    ): Boolean {
        require(relayId.matches(attempt) && relayDigest.matches(stamp))
        val response =
            call("claim", 3) {
                put("event", event.id)
                put("attempt", attempt)
                put("stamp", stamp)
            }
        require(response.opt("event") == event.id && response.opt("attempt") == attempt)
        return response.get("granted") as Boolean
    }

    suspend fun coordinate(
        item: RelayLocalResult,
        action: LocalAction,
    ): LocalReceipt {
        require(item.device == registration.device && registration.flags.results)
        val operation = action.name.lowercase()
        val response =
            call("result", 4) {
                put("event", item.event)
                put("attempt", item.attempt)
                put("action", operation)
            }
        require(response.opt("event") == item.event && response.opt("attempt") == item.attempt && response.opt("action") == operation)
        val receipt = LocalReceipt.entries.single { it.name.lowercase() == response.opt("state") }
        if (action == LocalAction.Read) require(receipt == LocalReceipt.Read)
        if (action == LocalAction.Posted) require(receipt == LocalReceipt.Posted || receipt == LocalReceipt.Read)
        return receipt
    }

    suspend fun posted(
        event: RelayEvent,
        attempt: String,
    ) {
        val response =
            call("posted", 3) {
                put("event", event.id)
                put("attempt", attempt)
            }
        require(response.opt("event") == event.id && response.opt("attempt") == attempt && response.opt("status") == "posted")
    }

    suspend fun read(event: RelayEvent) {
        val response = call("read", 2) { put("event", event.id) }
        require(response.opt("event") == event.id && response.opt("status") == "read")
    }

    suspend fun retire() {
        require(registration.stage == RelayStage.Retiring)
        require(call("retire", 1).opt("status") == "retired")
    }

    companion object {
        // No Dashboard cookies, auth interceptors, redirects, shared pool, or automatic POST retries.
        private val isolatedHttp by lazy { isolatedClient(OkHttpClient()) }

        internal fun isolatedClient(base: OkHttpClient): OkHttpClient =
            base
                .newBuilder()
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .cookieJar(CookieJar.NO_COOKIES)
                .cache(null)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(10, TimeUnit.SECONDS)
                .addNetworkInterceptor { chain ->
                    val request = chain.request()
                    try {
                        require(request.url.isHttps && request.header("Cookie") == null && request.method == "POST")
                        requireNotNull(request.tag(NativeWriteGuard::class.java)).verify()
                    } catch (aborted: NativeWriteGuardAbortedException) {
                        throw aborted
                    } catch (error: Exception) {
                        throw NativeWriteGuardAbortedException(error)
                    }
                    chain.proceed(request)
                }.build()
    }
}
