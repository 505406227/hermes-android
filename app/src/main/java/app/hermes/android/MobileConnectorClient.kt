package app.hermes.android

import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal const val DEVICE_HEADER = "X-Hermes-Mobile-Device-Token"
private val mobileId = Regex("[A-Za-z0-9_-]{1,96}")
private val mobileLease = Regex("[A-Za-z0-9_-]{32}")

internal fun supportsMobileActions(version: String) = version == "2.0.3" || version == "2.0.4"

/** Protocol v2 capability check without a hardcoded upper plugin-version ceiling. */
internal fun supportsMobileActions(setup: MobileSetupInfo): Boolean =
    setup.protocolVersion == MOBILE_CONNECTOR_PROTOCOL_VERSION && setup.pluginVersion != "2.0.2"

internal fun MobileClaimedRequest.toMobileTask(): MobileTask =
    MobileTask(
        id = id,
        lease = lease,
        operation = operation,
        arguments = arguments,
        expiresAt = expiresAt,
    )

internal fun ConnectorWireRegistration.toMobileDeviceRegistration(
    binding: MobileBinding,
    deviceName: String = "Hermes Android",
): MobileDeviceRegistration {
    val calendars =
        calendarAliases.map { alias ->
            MobileDeviceCalendarScope(
                id = alias.id,
                title = alias.title,
                writable = alias.writable,
            )
        }
    return MobileDeviceRegistration(
        deviceId = binding.id,
        name = deviceName,
        token = binding.token,
        grants = grants,
        scope =
            MobileDeviceScope(
                calendarIds = calendars.map { it.id },
                calendars = calendars,
                healthMetrics = healthMetrics.sorted(),
                healthWriteMetrics = healthWriteMetrics.sorted(),
                contactFields = contactFields.sorted(),
            ),
        features = features,
    )
}

internal class MobileBinding(
    val id: String,
    val token: String,
) {
    init {
        require(mobileId.matches(id))
    }
}

internal fun Api.mobileConnector(
    profile: String,
    guard: () -> Unit = {},
) = MobileConnectorClient(this, profile, guard)

internal class MobileSetupProblem(
    val explanation: String,
    val availability: SharingAvailability = SharingAvailability.NotSupported,
) : Exception(explanation)

internal class MobileConnectorClient(
    private val api: Api,
    private val profile: String,
    private val guard: () -> Unit,
    private val resources: (() -> Resources)? = null,
) {
    private val owner = requireNotNull(api.identity)
    private val generation = api.nativeGateway.authenticationGeneration
    private val http =
        api.authenticatedHttpClient
            .newBuilder()
            // Keep normal three-second polls warm, but retire idle sockets before the Webapp default of five seconds.
            // A pending POST claims work and cannot be replayed when the first response is lost.
            .connectionPool(ConnectionPool(1, 4, TimeUnit.SECONDS))
            .cache(null)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    private val base = requireNotNull(api.origin.resolve("/api/plugins/hermes-mobile-app-connector/"))
    internal val v2: MobileConnectorProtocolV2 by lazy { api.mobileConnectorV2(profile, guard) }
    private val lastSyncedFingerprints = ConcurrentHashMap<String, String>()

    init {
        require(nativeProfileName.matches(profile) && profile !in setOf("current", "all"))
    }

    /**
     * Protocol v2 setup check powered by [MobileConnectorProtocolV2]: validates
     * `protocol_version == 2`, `state == "ready"`, and profile membership without hardcoding a
     * `{"2.0.2","2.0.3","2.0.4"}` upper plugin-version ceiling.
     */
    suspend fun setupV2(): MobileSetupInfo = v2.setup()

    suspend fun setup(): String {
        api.services.requireMobileSetupRead()
        val info = send("setup")
        if (info.opt("protocol_version") != 2) throw MobileSetupProblem("手机连接器协议不兼容", SharingAvailability.Incompatible)
        if (info.opt("state") != "ready") throw MobileSetupProblem("手机连接器尚未就绪", SharingAvailability.Starting)
        val profiles = info.optJSONArray("profiles") ?: throw MobileSetupProblem("未能核实连接器的 Bot 范围", SharingAvailability.InvalidScope)
        val names = mutableSetOf<String>()
        for (index in 0 until profiles.length()) {
            val name = profiles.opt(index)
            if (name !is String || name.isBlank() || !names.add(name)) {
                throw MobileSetupProblem("连接器返回的 Bot 名单不完整或重复", SharingAvailability.InvalidScope)
            }
        }
        if (profile !in names) throw MobileSetupProblem("连接器未列出此 Bot", SharingAvailability.Unlisted)
        val version = info.opt("plugin_version")
        if (version !is String || version !in setOf("2.0.2", "2.0.3", "2.0.4")) {
            throw MobileSetupProblem("此手机连接器版本尚未验证", SharingAvailability.UnverifiedVersion)
        }
        return version
    }

    suspend fun register(
        binding: MobileBinding,
        alias: String?,
        location: Boolean = false,
        write: MobileActionGrant? = null,
    ) {
        require(write == null || !location && (alias != null) == (write == MobileActionGrant.Calendar))
        val grants = JSONArray()
        val ids = JSONArray()
        val calendars = JSONArray()
        if (alias != null) {
            val writable = write == MobileActionGrant.Calendar
            grants.put(if (writable) "calendar.write" else "calendar.read")
            ids.put(alias)
            calendars.put(JSONObject().put("id", alias).put("title", if (writable) "指定日历" else "手机忙闲").put("writable", writable))
        }
        if (write == MobileActionGrant.Reminders) grants.put("alarms.manage")
        if (location) grants.put("location.read")
        val scope =
            JSONObject()
                .put("calendar_ids", ids)
                .put("calendars", calendars)
                .put("health_metrics", JSONArray())
                .put("health_write_metrics", JSONArray())
                .put("contact_fields", JSONArray())
        val body =
            JSONObject()
                .put("name", "Hermes Android")
                .put("token", binding.token)
                .put("grants", grants)
                .put("scope", scope)
                .put("features", JSONArray())
        require(send("devices/${binding.id}", body).get("status") == "registered")
        lastSyncedFingerprints.remove(binding.id)
    }

    /**
     * Multi-grant V2 device registration honoring `#41` zero-scope-churn rule: supports
     * simultaneous calendar, reminders/alarms, location, contacts, and health scopes plus
     * `features: ["reminders.update", "reminders.query"]`, skipping redundant `PUT /devices/{id}`
     * when the canonical wire fingerprint has not changed.
     */
    suspend fun register(
        binding: MobileBinding,
        registration: ConnectorWireRegistration,
        deviceName: String = "Hermes Android",
    ): String {
        checkRegisterAllowed(binding)
        val deviceRegistration = registration.toMobileDeviceRegistration(binding, deviceName)
        val previous = lastSyncedFingerprints[binding.id]
        val next =
            try {
                v2.registerDeviceIfChanged(deviceRegistration, previous)
            } catch (failure: Throwable) {
                lastSyncedFingerprints.remove(binding.id)
                throw failure
            }
        lastSyncedFingerprints[binding.id] = next
        return next
    }

    suspend fun registerMultiGrant(
        binding: MobileBinding,
        grants: Set<String>,
        scope: MobileDeviceScope = MobileDeviceScope.EMPTY,
        features: Set<String> = emptySet(),
        deviceName: String = "Hermes Android",
    ): String {
        checkRegisterAllowed(binding)
        val deviceRegistration =
            MobileDeviceRegistration(
                deviceId = binding.id,
                name = deviceName,
                token = binding.token,
                grants = grants,
                scope = scope,
                features = features,
            )
        val previous = lastSyncedFingerprints[binding.id]
        val next =
            try {
                v2.registerDeviceIfChanged(deviceRegistration, previous)
            } catch (failure: Throwable) {
                lastSyncedFingerprints.remove(binding.id)
                throw failure
            }
        lastSyncedFingerprints[binding.id] = next
        return next
    }

    private fun issueMessage(issue: ServiceIssue?): String =
        resources?.invoke()?.let { connectionProblem(it, issue) } ?: issue?.name ?: ServiceIssue.CONNECTION.name

    private fun checkRegisterAllowed(binding: MobileBinding) {
        val services = api.services
        val target = services.rest(base.encodedPath + "devices/${binding.id}", "PUT", profile)
        // Narrowing/revocation PUTs may bypass transient local errors, never explicit server Retry-After.
        if (services.isServerDelayed(target)) {
            val remaining = services.remainingRetryAfterMs(target)
            throw MobileConnectorBusyException(
                issueMessage(services.state(target).issue),
                retryAfterMs = remaining,
            )
        }
    }

    suspend fun unpairV2(
        binding: MobileBinding,
        deviceName: String = "Hermes Android",
    ) {
        lastSyncedFingerprints.remove(binding.id)
        v2.unpairDevice(binding, deviceName)
    }

    /** A claim spends a lease. Never join an in-flight POST or retry it from a connectivity callback. */
    private fun checkPoll(binding: MobileBinding) {
        val services = api.services
        val target = services.rest(base.encodedPath + "devices/${binding.id}/pending", "POST", profile)
        val state = services.state(target)
        // The protocol already handles device-token rejection by renewing the registration once.
        if ((state.issue == ServiceIssue.PERMISSION || state.issue == ServiceIssue.AUTHENTICATION) &&
            (services.instancePath == ServicePath.LOOPBACK || !services.network.disconnected)
        ) {
            return
        }
        if (!services.mayRead(target)) {
            val remaining = services.remainingRetryAfterMs(target)
            throw MobileConnectorBusyException(issueMessage(state.issue), retryAfterMs = remaining)
        }
    }

    suspend fun claimV2(binding: MobileBinding): List<MobileClaimedRequest> {
        checkPoll(binding)
        return v2.claimPending(binding)
    }

    suspend fun completeV2(
        binding: MobileBinding,
        request: MobileClaimedRequest,
        result: MobileDeviceResultPayload,
        recovery: ForegroundResultDelivery? = null,
        beforeDeliver: (() -> Unit)? = null,
    ): MobileRequestRecord = v2.submitResult(binding, request, result, recovery, beforeDeliver)

    fun clearSyncedFingerprint(deviceId: String) {
        lastSyncedFingerprints.remove(deviceId)
    }

    /** Builds a [ConnectorBackgroundTransport] backed by protocol v2 with zero-scope-churn sync. */
    fun asBackgroundTransport(
        binding: MobileBinding,
        deviceName: String = "Hermes Android",
        executor: suspend (MobileClaimedRequest, Boolean) -> ConnectorBackgroundExecResult,
    ): ConnectorBackgroundTransport =
        asBackgroundTransportWithEpoch(binding, deviceName) { request, screenUnlocked, _ ->
            executor(request, screenUnlocked)
        }

    fun asBackgroundTransportWithEpoch(
        binding: MobileBinding,
        deviceName: String = "Hermes Android",
        executor: suspend (MobileClaimedRequest, Boolean, Long?) -> ConnectorBackgroundExecResult,
    ): ConnectorBackgroundTransport =
        object : ConnectorBackgroundTransport {
            override fun resetRegistrationCache() {
                clearSyncedFingerprint(binding.id)
            }

            override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
                register(binding, registration, deviceName)
            }

            override suspend fun claimPending(): List<MobileClaimedRequest> = claimV2(binding)

            override suspend fun executeAndSubmit(
                request: MobileClaimedRequest,
                screenUnlocked: Boolean,
            ): ConnectorBackgroundExecResult = executor(request, screenUnlocked, null)

            override suspend fun executeAndSubmit(
                request: MobileClaimedRequest,
                screenUnlocked: Boolean,
                expectedSessionEpoch: Long?,
            ): ConnectorBackgroundExecResult = executor(request, screenUnlocked, expectedSessionEpoch)
        }

    /** The connector's pairing belongs to the server install. Never request its key or change its pairing. */
    suspend fun pushConfiguration(): ServerPushConfiguration = parseServerPushConfiguration(send("pair"))

    suspend fun pushTarget(): RelayTarget {
        val info = setupV2()
        if (!supportsMobileActions(info)) {
            throw MobileSetupProblem("此连接器版本仅支持查看配置。登记提醒需 2.0.3 及以上版本。", SharingAvailability.UnverifiedVersion)
        }
        return RelayTarget.fromPairing(send("pair"))
    }

    /** The plugin cancels queued work if another device changes its grants. Check again after user review. */
    suspend fun verifyActive(
        binding: MobileBinding,
        task: MobileTask,
    ) {
        require(mobileId.matches(task.id))
        val row = send("requests/${task.id}")
        require(row.opt("profile") == profile && row.opt("device_id") == binding.id && row.opt("id") == task.id)
        require(row.opt("operation") == task.operation && row.opt("status") == "running")
        val arguments = requireNotNull(row.optJSONObject("arguments"))
        require(row.has("result") && row.isNull("result") && sameMobileJson(arguments, task.arguments))
        require((row.opt("expires_at") as? Number)?.toDouble() == task.expiresAt)
    }

    suspend fun claim(binding: MobileBinding): List<MobileTask> {
        checkPoll(binding)
        val response = send("devices/${binding.id}/pending", token = binding.token)
        return parseConnectorProtocolResponse("POST devices/${binding.id}/pending") {
            val rows = response.getJSONArray("requests")
            require(rows.length() <= 4)
            val seen = mutableSetOf<String>()
            List(rows.length()) {
                val row = rows.getJSONObject(it)
                require(row.get("profile") == profile && row.get("device_id") == binding.id && row.get("status") == "running")
                val id = row.get("id") as String
                val lease = row.get("lease") as String
                val created = (row.get("created_at") as Number).toDouble()
                val expires = (row.get("expires_at") as Number).toDouble()
                require(created.isFinite() && expires.isFinite() && created >= 0 && expires > created)
                require(mobileId.matches(id) && seen.add(id) && mobileLease.matches(lease))
                require(row.get("result") == JSONObject.NULL)
                MobileTask(id, lease, row.get("operation") as String, row.getJSONObject("arguments"), expires)
            }.sortedBy { it.expiresAt }
        }
    }

    suspend fun complete(
        binding: MobileBinding,
        task: MobileTask,
        result: JSONObject,
    ) {
        require(mobileId.matches(task.id))
        val body = JSONObject().put("lease", task.lease).put("result", result)
        val row =
            try {
                send("devices/${binding.id}/results/${task.id}", body, binding.token)
            } catch (_: IOException) {
                send("requests/${task.id}")
            } catch (error: ApiException) {
                if (error.httpCode !in setOf(409, 503)) throw error
                send("requests/${task.id}")
            }
        require(row.get("profile") == profile && row.get("device_id") == binding.id && row.get("id") == task.id)
        require(row.get("operation") == task.operation && row.get("status") == result.get("status"))
        require(sameMobileJson(row.get("result"), result) && sameMobileJson(row.get("arguments"), task.arguments))
    }

    suspend fun verifyReceipt(
        binding: MobileBinding,
        receipt: MobileReceipt,
    ) {
        require(mobileId.matches(receipt.id))
        receipt.checkRecord(binding, profile, send("requests/${receipt.id}"))
    }

    suspend fun inspectReceipt(
        binding: MobileBinding,
        receipt: MobileReceipt,
    ): MobileReceiptVerificationStatus {
        require(mobileId.matches(receipt.id))
        val path = "requests/${receipt.id}"
        val row =
            try {
                // Respect a server wait for this receipt only. A fresh manual check can discover changed access.
                val services = api.services
                val target = services.rest(base.encodedPath + path, profile = profile)
                val delayed = services.isServerDelayed(target) || services.state(target).issue == ServiceIssue.RATE_LIMITED
                if (delayed || !services.isCurrent(target)) services.requireRead(target)
                send(path) { missing ->
                    check(!missing.has("profile") || missing.opt("profile") == profile)
                    check(!missing.has("id") || missing.opt("id") == receipt.id)
                    check(!missing.has("device_id") || missing.opt("device_id") == binding.id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                return when (error.httpCode) {
                    404 -> MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE
                    401, 403 -> throw error
                    else -> MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED
                }
            } catch (_: Exception) {
                return MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED
            }
        return classifyServerReceiptRecord(binding, profile, receipt, row)
    }

    private suspend fun send(
        path: String,
        body: JSONObject? = null,
        token: String? = null,
        onNotFound: ((JSONObject) -> Unit)? = null,
    ): JSONObject {
        val callerContext = currentCoroutineContext()
        val check =
            NativeWriteGuard {
                callerContext.ensureActive()
                check(api.identity == owner && generation == api.nativeGateway.authenticationGeneration)
                guard()
            }
        val url = base.newBuilder().addPathSegments(path)
        if (path != "setup") url.addQueryParameter("profile", profile)
        val request = Request.Builder().url(url.build()).tag(NativeWriteGuard::class.java, check)
        val payload = body?.let { OneShotRequestBody(it.toString().encodeToByteArray(), "application/json".toMediaType()) }
        if (token != null) {
            request.header(DEVICE_HEADER, token).post(payload ?: OneShotRequestBody())
        } else if (payload != null) {
            request.put(payload)
        }
        return http.newCall(request.build()).awaitResponse { response ->
            if (response.code != 200) {
                if (response.code == 404 && onNotFound != null) {
                    // Some connector errors omit Content-Type. A blank or HTML proxy error cannot enable dismissal.
                    check.verify()
                    onNotFound(response.readCapabilityJson(allowMissingContentType = true) as JSONObject)
                }
                val retryHeader =
                    if (response.code == 429 || response.code == 503) response.header("Retry-After") else null
                throw ApiException("连接器请求失败", response.code, retryAfterHeader = retryHeader)
            }
            check.verify()
            response.readCapabilityJson() as JSONObject
        }
    }
}

internal enum class MobileReceiptVerificationStatus {
    VERIFIED_SETTLED,
    CONFIRMED_UNVERIFIABLE,
    TRANSIENT_OR_BLOCKED,
}

internal data class MobileReceiptVerificationItem(
    val receiptId: String,
    val deviceId: String,
    val status: MobileReceiptVerificationStatus,
    val detail: String,
)

internal data class MobileReceiptVerificationReport(
    val deviceId: String,
    val items: List<MobileReceiptVerificationItem>,
) {
    val settledIds: List<String>
        get() = items.filter { it.status == MobileReceiptVerificationStatus.VERIFIED_SETTLED }.map { it.receiptId }
    val unverifiableIds: Set<String>
        get() =
            items
                .filter { it.status == MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE }
                .mapTo(linkedSetOf()) { it.receiptId }
    val retryableIds: Set<String>
        get() =
            items
                .filter { it.status == MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED }
                .mapTo(linkedSetOf()) { it.receiptId }
}

internal fun classifyServerReceiptRecord(
    binding: MobileBinding,
    profile: String,
    receipt: MobileReceipt,
    row: JSONObject,
): MobileReceiptVerificationStatus {
    if (runCatching { receipt.checkRecord(binding, profile, row) }.isSuccess) {
        return MobileReceiptVerificationStatus.VERIFIED_SETTLED
    }
    val matchesDevice = !row.has("device_id") || row.isNull("device_id") || row.opt("device_id") == binding.id
    val matchesIdentity = row.opt("id") == receipt.id && row.opt("profile") == profile && matchesDevice
    val rowStatus = (row.opt("status") as? String)?.trim()?.lowercase()
    val validStatus = rowStatus in setOf("cancelled", "expired", "succeeded", "failed", "unavailable")
    val validResultShape = row.has("result") && (row.isNull("result") || row.optJSONObject("result") != null)
    return if (matchesIdentity && validStatus && validResultShape) {
        MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE
    } else {
        MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED
    }
}

private fun sameMobileJson(
    a: Any,
    b: Any,
): Boolean =
    when {
        a is JSONObject && b is JSONObject ->
            a.length() == b.length() && a.keys().asSequence().all { b.has(it) && sameMobileJson(a.get(it), b.get(it)) }
        a is JSONArray && b is JSONArray ->
            a.length() == b.length() && (0 until a.length()).all { sameMobileJson(a.get(it), b.get(it)) }
        else -> a == b
    }
