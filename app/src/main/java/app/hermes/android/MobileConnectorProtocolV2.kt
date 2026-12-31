package app.hermes.android

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// GET setup has no profile query. Keep the wait on this account's actual endpoint.
internal fun ServiceAvailability.mobileSetupTarget(): ServiceTarget = rest("/api/plugins/hermes-mobile-app-connector/setup")

internal fun ServiceAvailability.requireMobileSetupRead() {
    val target = mobileSetupTarget()
    // A new check can discover changed permissions or configuration, but cannot skip a server wait.
    if (isServerDelayed(target) || state(target).issue == ServiceIssue.RATE_LIMITED) requireRead(target)
}

internal const val MOBILE_CONNECTOR_PROTOCOL_VERSION = 2
internal const val MOBILE_CONNECTOR_MAX_CLAIM_BATCH = 4
internal const val MOBILE_CONNECTOR_LEASE_SECONDS = 35
internal const val MOBILE_CONNECTOR_MAX_RESULT_BYTES = 128_000

/** Computes JSON byte length under Python `json.dumps(ensure_ascii=True)` escaping (`\uXXXX` per UTF-16 non-ASCII char). */
internal fun jsonAsciiEscapedByteSize(json: String): Int {
    var total = 0
    for (ch in json) {
        total += if (ch.code >= 0x80) 6 else 1
    }
    return total
}

internal const val MOBILE_CONNECTOR_MAX_ARGS_BYTES = 16_000
internal const val MOBILE_CONNECTOR_MAX_GRANTS = 16
internal const val MOBILE_CONNECTOR_MAX_FEATURES = 64
internal const val MOBILE_CONNECTOR_MAX_CALENDARS = 128
internal const val MOBILE_CONNECTOR_MIN_TOKEN_LENGTH = 32
internal const val MOBILE_CONNECTOR_MAX_TOKEN_LENGTH = 128

internal val MOBILE_CONNECTOR_VALID_GRANTS: Set<String> =
    setOf(
        "calendar.read",
        "calendar.write",
        "reminders.read",
        "reminders.write",
        "health.read",
        "health.write",
        "location.read",
        "contacts.read",
        "alarms.manage",
    )

internal val MOBILE_CONNECTOR_SUPPORTED_FEATURES: Set<String> =
    setOf(
        "reminders.update",
        "reminders.query",
    )

internal val MOBILE_CONNECTOR_CONTACT_FIELDS: Set<String> =
    setOf("phone", "email", "birthday", "address")

internal val MOBILE_CONNECTOR_HEALTH_WRITE_METRICS: Set<String> =
    setOf(
        "weight",
        "body_fat",
        "dietary_energy",
        "protein",
        "carbohydrates",
        "fat",
        "sugar",
        "fiber",
        "sodium",
        "caffeine",
        "water",
        "mindful_minutes",
    )

internal val MOBILE_CONNECTOR_HEALTH_METRICS: Set<String> =
    MOBILE_CONNECTOR_HEALTH_WRITE_METRICS +
        setOf(
            "steps",
            "walking_running_distance",
            "cycling_distance",
            "flights_climbed",
            "active_energy",
            "resting_energy",
            "exercise_minutes",
            "stand_minutes",
            "heart_rate",
            "resting_heart_rate",
            "walking_heart_rate",
            "heart_rate_variability",
            "vo2_max",
            "respiratory_rate",
            "blood_oxygen",
            "blood_pressure",
            "blood_glucose",
            "wrist_temperature",
            "lean_body_mass",
            "body_mass_index",
            "height",
            "sleep",
            "workouts",
        )

internal val MOBILE_CONNECTOR_RESULT_STATUSES: Set<String> =
    setOf("succeeded", "unavailable", "failed")

private val v2DeviceIdRegex = Regex("[A-Za-z0-9_-]{1,128}")
private val v2RequestIdRegex = Regex("[A-Za-z0-9_-]{1,96}")
private val v2LeaseRegex = Regex("[A-Za-z0-9_-]{32}")
private val v2InstallIdRegex = Regex("[0-9a-f]{64}")
private val v2InstallKeyRegex = Regex("[A-Za-z0-9_-]{32,256}")
private val v2PairSources = setOf("config", "environment", "plugin")
private val v2LoopbackHosts = setOf("localhost", "127.0.0.1", "::1")

internal sealed class MobileConnectorProtocolException(
    val httpCode: Int,
    message: String,
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

/** HTTP 401: missing/short device token or expired dashboard session. */
internal class MobileDeviceTokenRequiredException(
    message: String = "设备配对令牌缺失或登录已失效",
) : MobileConnectorProtocolException(401, message)

/** HTTP 403: device_id + token rejected by bridge; dashboard session remains valid. */
internal class MobileDeviceTokenRejectedException(
    message: String = "设备配对令牌已失效，请重新登记设备",
) : MobileConnectorProtocolException(403, message)

/** HTTP 409: bridge/pairing refusal (stale lease, revoked request, or conflicting install key). */
internal class MobileConnectorConflictException(
    message: String = "连接器拒绝了此次请求",
) : MobileConnectorProtocolException(409, message)

/** HTTP 503: profile storage locked or temporarily unavailable (safe to retry). */
internal class MobileConnectorBusyException(
    message: String = "连接器存储繁忙，请稍后重试",
    retryAfterMs: Long? = null,
) : MobileConnectorProtocolException(503, message, retryAfterMs)

/** HTTP 400 / 404 / 415 / 422 / 429 or other protocol error. */
internal class MobileConnectorRequestException(
    httpCode: Int,
    message: String,
    retryAfterMs: Long? = null,
) : MobileConnectorProtocolException(httpCode, message, retryAfterMs)

/** HTTP 200 response payload failed protocol schema validation (missing/mistyped fields). */
internal class MobileConnectorMalformedResponseException(
    message: String,
    cause: Throwable? = null,
) : MobileConnectorProtocolException(0, message, cause = cause)

internal inline fun <T> parseConnectorProtocolResponse(
    context: String,
    block: () -> T,
): T =
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (protocol: MobileConnectorProtocolException) {
        throw protocol
    } catch (error: JSONException) {
        throw MobileConnectorMalformedResponseException(
            "连接器响应格式无效（$context）：${error.message ?: "JSON 字段缺失或类型错误"}",
            error,
        )
    } catch (error: IllegalArgumentException) {
        throw MobileConnectorMalformedResponseException(
            "连接器响应格式无效（$context）：${error.message ?: "字段值无效"}",
            error,
        )
    } catch (error: ClassCastException) {
        throw MobileConnectorMalformedResponseException(
            "连接器响应格式无效（$context）：${error.message ?: "字段类型不匹配"}",
            error,
        )
    } catch (error: NullPointerException) {
        throw MobileConnectorMalformedResponseException(
            "连接器响应格式无效（$context）：${error.message ?: "缺少必需字段"}",
            error,
        )
    }

internal data class MobileSetupInfo(
    val protocolVersion: Int,
    val pluginVersion: String,
    val state: String,
    val profiles: List<String>,
)

internal data class MobileDeviceCalendarScope(
    val id: String,
    val title: String,
    val writable: Boolean,
) {
    init {
        require(id.isNotEmpty() && id.length <= 256) { "Invalid calendar id length" }
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("title", title.take(300))
            .put("writable", writable)
}

internal data class MobileDeviceScope(
    val calendarIds: List<String> = emptyList(),
    val calendars: List<MobileDeviceCalendarScope> = emptyList(),
    val healthMetrics: List<String> = emptyList(),
    val healthWriteMetrics: List<String> = emptyList(),
    val contactFields: List<String> = emptyList(),
) {
    init {
        require(calendarIds.size <= MOBILE_CONNECTOR_MAX_CALENDARS) { "Too many calendar ids" }
        require(calendars.size <= MOBILE_CONNECTOR_MAX_CALENDARS) { "Too many calendar descriptors" }
        require(calendarIds.all { it.isNotEmpty() && it.length <= 256 }) { "Invalid calendar id" }
        val idSet = calendarIds.toSet()
        require(calendars.all { it.id in idSet }) { "Calendar details must belong to calendar_ids" }
        require(healthMetrics.all { it in MOBILE_CONNECTOR_HEALTH_METRICS }) { "Unknown health metric" }
        require(healthWriteMetrics.all { it in MOBILE_CONNECTOR_HEALTH_WRITE_METRICS }) {
            "Unknown health write metric"
        }
        require(contactFields.all { it in MOBILE_CONNECTOR_CONTACT_FIELDS }) { "Unknown contact field" }
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("calendar_ids", JSONArray(calendarIds.distinct().sorted()))
            .put("calendars", JSONArray(calendars.sortedBy { it.id }.map { it.toJson() }))
            .put("health_metrics", JSONArray(healthMetrics.distinct().sorted()))
            .put("health_write_metrics", JSONArray(healthWriteMetrics.distinct().sorted()))
            .put("contact_fields", JSONArray(contactFields.distinct().sorted()))

    companion object {
        val EMPTY = MobileDeviceScope()
    }
}

internal data class MobileDeviceRegistration(
    val deviceId: String,
    val name: String,
    val token: String,
    val grants: Set<String>,
    val scope: MobileDeviceScope = MobileDeviceScope.EMPTY,
    val features: Set<String> = emptySet(),
) {
    init {
        require(v2DeviceIdRegex.matches(deviceId)) { "Invalid device_id" }
        require(name.isNotBlank() && name.length <= 128) { "Invalid device name" }
        require(token.length in MOBILE_CONNECTOR_MIN_TOKEN_LENGTH..MOBILE_CONNECTOR_MAX_TOKEN_LENGTH) {
            "Device token must be 32..128 chars"
        }
        require(grants.size <= MOBILE_CONNECTOR_MAX_GRANTS) { "Too many grants" }
        require(grants.all { it in MOBILE_CONNECTOR_VALID_GRANTS }) { "Unknown grant" }
        require(features.size <= MOBILE_CONNECTOR_MAX_FEATURES) { "Too many features" }
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("name", name)
            .put("grants", JSONArray(grants.sorted()))
            .put("token", token)
            .put("scope", scope.toJson())
            .put("features", JSONArray(features.sorted()))

    /**
     * Deterministic fingerprint of the wire payload. Upstream `bridge.db` cancels ALL in-flight
     * and cached requests whenever `PUT /devices/{id}` changes `scope` or `features`, so callers
     * should skip re-registering when the fingerprint has not changed.
     */
    fun canonicalFingerprint(): String = toJson().toString()
}

internal data class MobileClaimedRequest(
    val id: String,
    val profile: String,
    val deviceId: String,
    val operation: String,
    val arguments: JSONObject,
    val status: String,
    val createdAt: Double,
    val expiresAt: Double,
    val lease: String,
    val claimedAt: Double? = null,
) {
    fun effectiveDeadlineSeconds(leaseSeconds: Double = MOBILE_CONNECTOR_LEASE_SECONDS.toDouble()): Double {
        val leaseDeadline = claimedAt?.takeIf { it.isFinite() && it >= 0.0 }?.plus(leaseSeconds)
        return if (leaseDeadline != null) maxOf(expiresAt, leaseDeadline) else expiresAt
    }

    fun effectiveDeadlineWallMs(leaseSeconds: Long = MOBILE_CONNECTOR_LEASE_SECONDS.toLong()): Long =
        (effectiveDeadlineSeconds(leaseSeconds.toDouble()) * 1_000.0).toLong()

    fun isExpiredAt(
        nowWallMs: Long,
        leaseSeconds: Long = MOBILE_CONNECTOR_LEASE_SECONDS.toLong(),
    ): Boolean = !expiresAt.isFinite() || nowWallMs.toDouble() >= effectiveDeadlineSeconds(leaseSeconds.toDouble()) * 1_000.0

    fun withClaimedAtIfMissing(claimedAtSeconds: Double): MobileClaimedRequest =
        if (claimedAt != null) this else copy(claimedAt = claimedAtSeconds)
}

internal data class MobileRequestRecord(
    val id: String,
    val profile: String,
    val deviceId: String?,
    val operation: String,
    val arguments: JSONObject,
    val status: String,
    val createdAt: Double,
    val expiresAt: Double,
    val result: JSONObject?,
)

internal data class MobileDeviceResultPayload(
    val status: String,
    val data: Any? = null,
    val error: String? = null,
    val observedAt: Instant = Instant.now(),
) {
    init {
        require(status in MOBILE_CONNECTOR_RESULT_STATUSES) { "Invalid device result status: $status" }
    }

    fun toJson(): JSONObject =
        JSONObject().apply {
            put("status", status)
            if (data != null) put("data", data)
            if (error != null) put("error", error)
            put("observed_at", observedAt.toString())
        }

    fun encodedByteSize(): Int = jsonAsciiEscapedByteSize(toJson().toString())

    fun validateSizeLimit() {
        val bytes = encodedByteSize()
        require(bytes <= MOBILE_CONNECTOR_MAX_RESULT_BYTES) {
            "Device result exceeds 128000 byte limit ($bytes bytes)"
        }
    }
}

internal data class MobilePushPairStatus(
    val paired: Boolean,
    val installId: String?,
    val relayUrl: String?,
    val source: String?,
    val notificationsReady: Boolean,
)

internal data class MobilePushPairResult(
    val installKey: String,
    val installId: String,
    val previewKey: String,
    val relayUrl: String,
    val source: String,
    val notificationsReady: Boolean,
)

internal fun validateConnectorRelayUrl(relayUrl: String): String {
    require(relayUrl.isNotEmpty()) { "Relay URL is required" }
    require(relayUrl.none { it.isWhitespace() || it.code < 0x20 || it.code >= 0x7F }) {
        "Relay URL must not contain whitespace or control characters"
    }
    require('?' !in relayUrl && '#' !in relayUrl) {
        "Relay URL must not carry a query string or fragment"
    }
    val parsed = requireNotNull(relayUrl.toHttpUrlOrNull()) { "Relay URL is invalid" }
    require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
        "Relay URL must not carry userinfo"
    }
    val allowedScheme = parsed.isHttps || (parsed.scheme == "http" && parsed.host in v2LoopbackHosts)
    require(allowedScheme) { "Relay URL must start with https:// (http:// only for localhost)" }
    return relayUrl.trimEnd('/')
}

internal fun validateConnectorInstallKey(installKey: String): String {
    require(v2InstallKeyRegex.matches(installKey)) {
        "Install key must be 32..256 URL-safe ASCII characters"
    }
    return installKey
}

internal fun Api.mobileConnectorV2(
    profile: String,
    guard: () -> Unit = {},
): MobileConnectorProtocolV2 = MobileConnectorProtocolV2(this, profile, guard)

/**
 * Full Hermes Mobile App Connector protocol v2 client (`hermes-mobile-app-connector` >= 2.0.4).
 *
 * Uses `protocol_version == 2` capability checks instead of a hardcoded plugin-version allowlist,
 * separates HTTP 403 (device token rejected) from HTTP 401 (missing token / expired dashboard
 * session), enforces the 128 KB result cap, and supports full `/pair` and `/sessions/silent` routes.
 */
internal class MobileConnectorProtocolV2(
    private val api: Api,
    private val profile: String,
    private val guard: () -> Unit = {},
    private val clockWallMs: () -> Long = System::currentTimeMillis,
) {
    private val owner = requireNotNull(api.identity) { "Authenticated dashboard identity required" }
    private val generation = api.nativeGateway.authenticationGeneration
    private val http =
        api.authenticatedHttpClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(1, 4, TimeUnit.SECONDS))
            .cache(null)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    private val base = requireNotNull(api.origin.resolve("/api/plugins/hermes-mobile-app-connector/"))

    init {
        require(nativeProfileName.matches(profile) && profile !in setOf("current", "all")) {
            "Invalid profile name: $profile"
        }
    }

    suspend fun setup(): MobileSetupInfo {
        api.services.requireMobileSetupRead()
        val info = send(method = "GET", path = "setup", includeProfile = false)
        val protocol = (info.opt("protocol_version") as? Number)?.toInt()
        if (protocol != MOBILE_CONNECTOR_PROTOCOL_VERSION) {
            throw MobileSetupProblem("手机连接器协议不兼容", SharingAvailability.Incompatible)
        }
        val state = info.opt("state") as? String
        if (state != "ready") {
            throw MobileSetupProblem("手机连接器尚未就绪", SharingAvailability.Starting)
        }
        val profilesJson =
            info.optJSONArray("profiles")
                ?: throw MobileSetupProblem("未能核实连接器的 Bot 范围", SharingAvailability.InvalidScope)
        val profiles = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (index in 0 until profilesJson.length()) {
            val name = profilesJson.opt(index)
            if (name !is String || name.isBlank() || !seen.add(name)) {
                throw MobileSetupProblem("连接器返回的 Bot 名单不完整或重复", SharingAvailability.InvalidScope)
            }
            profiles.add(name)
        }
        if (profile !in seen) {
            throw MobileSetupProblem("连接器未列出此 Bot", SharingAvailability.Unlisted)
        }
        val version = (info.opt("plugin_version") as? String)?.trim().orEmpty()
        if (version.isEmpty()) {
            throw MobileSetupProblem("连接器未报告版本号", SharingAvailability.Incompatible)
        }
        return MobileSetupInfo(
            protocolVersion = protocol,
            pluginVersion = version,
            state = state,
            profiles = profiles,
        )
    }

    suspend fun registerDevice(registration: MobileDeviceRegistration) {
        val response =
            send(
                method = "PUT",
                path = "devices/${registration.deviceId}",
                body = registration.toJson(),
            )
        parseConnectorProtocolResponse("PUT devices/${registration.deviceId}") {
            require(response.optString("status") == "registered") { "Unexpected device registration status" }
        }
    }

    /**
     * Registers only when [registration] differs from [lastSyncedFingerprint], preventing
     * gratuitous `PUT /devices/{id}` churn that would cancel in-flight requests in upstream
     * `bridge.db`. Returns the new canonical fingerprint.
     */
    suspend fun registerDeviceIfChanged(
        registration: MobileDeviceRegistration,
        lastSyncedFingerprint: String?,
    ): String {
        val nextFingerprint = registration.canonicalFingerprint()
        if (nextFingerprint == lastSyncedFingerprint) {
            return nextFingerprint
        }
        registerDevice(registration)
        return nextFingerprint
    }

    /** Upstream has no DELETE /devices/{id}; empty grants & scope cancel pending work and unpair. */
    suspend fun unpairDevice(
        binding: MobileBinding,
        name: String = "Hermes Android",
    ) {
        registerDevice(
            MobileDeviceRegistration(
                deviceId = binding.id,
                name = name,
                token = binding.token,
                grants = emptySet(),
                scope = MobileDeviceScope.EMPTY,
                features = emptySet(),
            ),
        )
    }

    suspend fun claimPending(binding: MobileBinding): List<MobileClaimedRequest> {
        require(binding.token.length >= MOBILE_CONNECTOR_MIN_TOKEN_LENGTH) { "Device token too short" }
        val claimStartSec = clockWallMs() / 1_000.0
        val response =
            send(
                method = "POST",
                path = "devices/${binding.id}/pending",
                body = JSONObject(),
                deviceToken = binding.token,
            )
        return parseConnectorProtocolResponse("POST devices/${binding.id}/pending") {
            val rows = response.getJSONArray("requests")
            require(rows.length() <= MOBILE_CONNECTOR_MAX_CLAIM_BATCH) {
                "Connector returned more than $MOBILE_CONNECTOR_MAX_CLAIM_BATCH claimed requests"
            }
            val seen = mutableSetOf<String>()
            List(rows.length()) { idx ->
                val row = rows.getJSONObject(idx)
                val id = row.getString("id")
                val rowProfile = row.getString("profile")
                val rowDevice = row.getString("device_id")
                val status = row.getString("status")
                val lease = row.getString("lease")
                val operation = row.getString("operation")
                val createdAt = (row.get("created_at") as Number).toDouble()
                val expiresAt = (row.get("expires_at") as Number).toDouble()
                val claimedAt =
                    (row.opt("claimed_at") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
                        ?: claimStartSec
                require(rowProfile == profile && rowDevice == binding.id && status == "running") {
                    "Claimed request metadata mismatch"
                }
                require(createdAt.isFinite() && expiresAt.isFinite() && createdAt >= 0.0 && expiresAt > createdAt) {
                    "Invalid claimed request timestamps"
                }
                require(v2RequestIdRegex.matches(id) && seen.add(id) && v2LeaseRegex.matches(lease)) {
                    "Invalid claimed request id or lease"
                }
                require(row.isNull("result")) { "Claimed request must not carry a prior result" }
                MobileClaimedRequest(
                    id = id,
                    profile = rowProfile,
                    deviceId = rowDevice,
                    operation = operation,
                    arguments = row.getJSONObject("arguments"),
                    status = status,
                    createdAt = createdAt,
                    expiresAt = expiresAt,
                    lease = lease,
                    claimedAt = claimedAt,
                )
            }.sortedBy { it.expiresAt }
        }
    }

    suspend fun submitResult(
        binding: MobileBinding,
        request: MobileClaimedRequest,
        result: MobileDeviceResultPayload,
        recovery: ForegroundResultDelivery? = null,
        beforeDeliver: (() -> Unit)? = null,
    ): MobileRequestRecord {
        require(v2RequestIdRegex.matches(request.id)) { "Invalid request_id" }
        require(v2LeaseRegex.matches(request.lease)) { "Invalid lease" }
        require(request.profile == profile && request.deviceId == binding.id && request.status == "running")
        require(request.createdAt.isFinite() && request.expiresAt.isFinite() && request.expiresAt > request.createdAt)
        require(binding.token.length >= MOBILE_CONNECTOR_MIN_TOKEN_LENGTH) { "Device token too short" }
        result.validateSizeLimit()
        // Freeze exactly one result. Neither a read-back nor a manual retry may run the executor.
        val original = request.copy(arguments = JSONObject(request.arguments.toString()))
        val resultJson = JSONObject(result.toJson().toString())
        val payload = JSONObject().put("lease", request.lease).put("result", resultJson)
        val path = "devices/${binding.id}/results/${request.id}"
        val services = api.services
        val target = services.rest(base.encodedPath + path, "POST", profile)
        val route = services.epochFor(target)
        val receipt = services.rest(base.encodedPath + "requests/${request.id}", profile = profile)

        fun canResubmit(): Boolean =
            resultJson.optString("status") == "succeeded" &&
                recovery?.valid() == true &&
                api.services === services &&
                route == services.epochFor(target) &&
                services.mayRead(target, manual = true)

        suspend fun readReceipt(manual: Boolean = false): MobileRequestRecord {
            services.requireRead(receipt, manual)
            return getRequest(request.id)
        }

        suspend fun deliver(manual: Boolean): MobileRequestRecord {
            val guardAborted = AtomicBoolean(false)
            val raw =
                try {
                    send(
                        method = "POST",
                        path = path,
                        body = payload,
                        deviceToken = binding.token,
                        beforeSend = {
                            try {
                                beforeDeliver?.invoke()
                                if (manual) check(canResubmit())
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (aborted: Throwable) {
                                guardAborted.set(true)
                                throw aborted
                            }
                        },
                    )
                } catch (failure: Throwable) {
                    if (guardAborted.get()) throw NativeWriteGuardAbortedException(failure)
                    throw failure
                }
            return parseConnectorProtocolResponse("POST $path") {
                verifyCompletedRecord(parseRequestRecord(raw), binding, original, resultJson)
            }
        }

        fun waiting(record: MobileRequestRecord): Boolean =
            record.status == "running" && record.result == null && sameRequest(record, binding, original)

        suspend fun checkAfter(failure: IOException): MobileRequestRecord {
            if (failure is NativeWriteGuardAbortedException) throw failure
            if (failure is MobileConnectorProtocolException &&
                failure !is MobileConnectorConflictException &&
                failure !is MobileConnectorBusyException
            ) {
                throw failure
            }
            return try {
                readReceipt()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw failure
            }
        }

        try {
            return deliver(manual = false)
        } catch (failure: IOException) {
            if (failure is NativeWriteGuardAbortedException) throw failure
            // The sole automatic follow-up is a GET. A conflict may mean a rotated lease.
            val first = checkAfter(failure)
            if (matchesCompletedRecord(first, binding, original, resultJson)) return first
            if (!waiting(first) || failure is MobileConnectorConflictException || recovery == null || !canResubmit()) {
                throw failure
            }
            val choice = recovery.offer()
            if (choice == ResultDeliveryChoice.CANCEL || !recovery.valid()) throw failure
            if (choice == ResultDeliveryChoice.RESUBMIT && !recovery.confirmStillAuthorized()) throw failure
            // The original response might have landed while the person was deciding.
            val latest = readReceipt(manual = true)
            if (matchesCompletedRecord(latest, binding, original, resultJson)) return latest
            if (choice != ResultDeliveryChoice.RESUBMIT || !waiting(latest) || !canResubmit()) throw failure
            return try {
                deliver(manual = true)
            } catch (second: IOException) {
                val proof = checkAfter(second)
                if (!matchesCompletedRecord(proof, binding, original, resultJson)) throw second
                proof
            }
        }
    }

    suspend fun getRequest(requestId: String): MobileRequestRecord {
        require(v2RequestIdRegex.matches(requestId)) { "Invalid request_id" }
        val raw = send(method = "GET", path = "requests/$requestId")
        return parseConnectorProtocolResponse("GET requests/$requestId") { parseRequestRecord(raw) }
    }

    suspend fun getPairStatus(): MobilePushPairStatus =
        parseConnectorProtocolResponse("GET pair") { parsePairStatus(send(method = "GET", path = "pair")) }

    suspend fun pairPush(
        relayUrl: String,
        installKey: String? = null,
    ): MobilePushPairResult {
        val cleanUrl = validateConnectorRelayUrl(relayUrl)
        val body =
            JSONObject()
                .put("relay_url", cleanUrl)
                .apply {
                    if (installKey != null) {
                        put("install_key", validateConnectorInstallKey(installKey))
                    }
                }
        val raw = send(method = "POST", path = "pair", body = body)
        return parseConnectorProtocolResponse("POST pair") { parsePairResult(raw) }
    }

    suspend fun unpairPush(): MobilePushPairStatus =
        parseConnectorProtocolResponse("DELETE pair") { parsePairStatus(send(method = "DELETE", path = "pair")) }

    suspend fun getSilentSessions(): List<String> {
        val raw = send(method = "GET", path = "sessions/silent")
        return parseConnectorProtocolResponse("GET sessions/silent") {
            val array = raw.getJSONArray("silent")
            List(array.length()) { index ->
                val id = array.opt(index)
                require(id is String && id.isNotBlank()) { "Invalid silent session id" }
                id
            }
        }
    }

    private fun parseRequestRecord(row: JSONObject): MobileRequestRecord {
        val id = row.getString("id")
        val rowProfile = row.getString("profile")
        val deviceId = if (row.isNull("device_id")) null else row.getString("device_id")
        val operation = row.getString("operation")
        val arguments = row.getJSONObject("arguments")
        val status = row.getString("status")
        val createdAt = (row.get("created_at") as Number).toDouble()
        val expiresAt = (row.get("expires_at") as Number).toDouble()
        require(row.has("result")) { "Missing result state" }
        val result = if (row.isNull("result")) null else row.getJSONObject("result")
        require(createdAt.isFinite() && expiresAt.isFinite()) { "Invalid request record timestamps" }
        return MobileRequestRecord(
            id = id,
            profile = rowProfile,
            deviceId = deviceId,
            operation = operation,
            arguments = arguments,
            status = status,
            createdAt = createdAt,
            expiresAt = expiresAt,
            result = result,
        )
    }

    private fun sameRequest(
        record: MobileRequestRecord,
        binding: MobileBinding,
        request: MobileClaimedRequest,
    ): Boolean =
        record.profile == profile &&
            record.deviceId == binding.id &&
            record.id == request.id &&
            record.createdAt == request.createdAt &&
            record.expiresAt == request.expiresAt &&
            record.operation == request.operation &&
            sameV2Json(record.arguments, request.arguments)

    private fun matchesCompletedRecord(
        record: MobileRequestRecord,
        binding: MobileBinding,
        request: MobileClaimedRequest,
        expectedResult: JSONObject,
    ): Boolean =
        sameRequest(record, binding, request) &&
            record.status == expectedResult.optString("status") &&
            record.result != null &&
            sameV2Json(record.result, expectedResult)

    private fun verifyCompletedRecord(
        record: MobileRequestRecord,
        binding: MobileBinding,
        request: MobileClaimedRequest,
        expectedResult: JSONObject,
    ): MobileRequestRecord {
        require(matchesCompletedRecord(record, binding, request, expectedResult)) {
            "Server completion record disagreed with submitted result"
        }
        return record
    }

    private fun parsePairStatus(info: JSONObject): MobilePushPairStatus {
        val expectedKeys = setOf("paired", "install_id", "relay_url", "source", "notifications_ready")
        require(info.keys().asSequence().toSet() == expectedKeys) { "Unexpected /pair response fields" }
        val paired = info.get("paired") as Boolean
        val notificationsReady = info.get("notifications_ready") as Boolean
        val installId = if (info.isNull("install_id")) null else info.getString("install_id")
        val relayUrl = if (info.isNull("relay_url")) null else info.getString("relay_url")
        val source = if (info.isNull("source")) null else info.getString("source")
        require(installId == null || v2InstallIdRegex.matches(installId)) { "Invalid install_id digest" }
        require(source == null || source in v2PairSources) { "Unknown pairing source" }
        if (relayUrl != null) validateConnectorRelayUrl(relayUrl)
        if (paired) {
            require(installId != null && relayUrl != null && source != null) {
                "Paired status must include install_id, relay_url, and source"
            }
        }
        return MobilePushPairStatus(
            paired = paired,
            installId = installId,
            relayUrl = relayUrl,
            source = source,
            notificationsReady = notificationsReady,
        )
    }

    private fun parsePairResult(info: JSONObject): MobilePushPairResult {
        val expectedKeys =
            setOf("install_key", "install_id", "preview_key", "relay_url", "source", "notifications_ready")
        require(info.keys().asSequence().toSet() == expectedKeys) {
            "Unexpected POST /pair response fields"
        }
        val installKey = info.getString("install_key")
        val installId = info.getString("install_id")
        val previewKey = info.getString("preview_key")
        val relayUrl = info.getString("relay_url")
        val source = info.getString("source")
        val notificationsReady = info.get("notifications_ready") as Boolean
        require(installKey.isNotEmpty() && v2InstallIdRegex.matches(installId)) { "Invalid install key/id" }
        require(source in v2PairSources) { "Unknown pairing source" }
        require(decodePreviewKeyBytes(previewKey).size == 32) { "preview_key must decode to 32 bytes" }
        if (relayUrl.isNotEmpty()) validateConnectorRelayUrl(relayUrl)
        return MobilePushPairResult(
            installKey = installKey,
            installId = installId,
            previewKey = previewKey,
            relayUrl = relayUrl,
            source = source,
            notificationsReady = notificationsReady,
        )
    }

    private suspend fun send(
        method: String,
        path: String,
        body: JSONObject? = null,
        deviceToken: String? = null,
        includeProfile: Boolean = true,
        beforeSend: () -> Unit = {},
    ): JSONObject {
        val callerContext = currentCoroutineContext()
        val check =
            NativeWriteGuard {
                callerContext.ensureActive()
                check(api.identity == owner && generation == api.nativeGateway.authenticationGeneration)
                guard()
                beforeSend()
            }
        val url = base.newBuilder().addPathSegments(path)
        if (includeProfile) url.addQueryParameter("profile", profile)
        val requestBuilder = Request.Builder().url(url.build()).tag(NativeWriteGuard::class.java, check)
        if (deviceToken != null) {
            requestBuilder.header(DEVICE_HEADER, deviceToken)
        }
        val jsonMediaType = "application/json; charset=utf-8".toMediaType()
        val payloadBytes = (body?.toString() ?: "{}").toByteArray(Charsets.UTF_8)
        when (method) {
            "GET" -> requestBuilder.get()
            "DELETE" -> requestBuilder.delete()
            "PUT" ->
                requestBuilder.put(
                    OneShotRequestBody(
                        requireNotNull(body).toString().toByteArray(Charsets.UTF_8),
                        jsonMediaType,
                    ),
                )
            "POST" -> requestBuilder.post(OneShotRequestBody(payloadBytes, jsonMediaType))
            else -> error("Unsupported HTTP method: $method")
        }
        return http.newCall(requestBuilder.build()).awaitResponse { res ->
            if (res.code != 200) {
                val retryMs =
                    if (res.code == 429 || res.code == 503) {
                        retryAfterMillis(res.header("Retry-After"), res.header("Date"))
                    } else {
                        null
                    }
                throw mapHttpError(res.code, deviceToken != null, readDetailSafe(res), retryMs)
            }
            check.verify()
            parseConnectorProtocolResponse("$method $path") { res.readCapabilityJson() as JSONObject }
        }
    }

    private fun readDetailSafe(response: Response): String? =
        runCatching {
            val raw = response.peekBody(4096).string()
            if (raw.isBlank()) return@runCatching null
            val detail = JSONObject(raw).opt("detail")
            (detail as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { sanitizeFreeTextHostPaths(it).take(512) }
        }.getOrNull()

    private fun mapHttpError(
        code: Int,
        hasDeviceToken: Boolean,
        detail: String?,
        retryAfterMs: Long? = null,
    ): MobileConnectorProtocolException =
        when (code) {
            401 -> MobileDeviceTokenRequiredException(detail ?: "设备配对令牌缺失或登录已失效")
            403 ->
                if (hasDeviceToken) {
                    MobileDeviceTokenRejectedException(detail ?: "设备配对令牌已失效，请重新登记设备")
                } else {
                    MobileConnectorRequestException(403, detail ?: "当前账号无权访问此连接器接口")
                }
            409 -> MobileConnectorConflictException(detail ?: "连接器拒绝了此次请求")
            429 -> MobileConnectorRequestException(429, detail ?: "请求过于频繁，请稍后重试", retryAfterMs)
            503 -> MobileConnectorBusyException(detail ?: "连接器存储繁忙，请稍后重试", retryAfterMs)
            else -> MobileConnectorRequestException(code, detail ?: "连接器请求失败 (HTTP $code)", retryAfterMs)
        }
}

private fun decodePreviewKeyBytes(encoded: String): ByteArray =
    try {
        java.util.Base64
            .getDecoder()
            .decode(encoded)
    } catch (_: Throwable) {
        Base64.decode(encoded, Base64.DEFAULT)
    }

private fun sameV2Json(
    a: Any?,
    b: Any?,
): Boolean =
    when {
        a === b -> true
        a is JSONObject && b is JSONObject ->
            a.length() == b.length() &&
                a.keys().asSequence().all { key -> b.has(key) && sameV2Json(a.opt(key), b.opt(key)) }
        a is JSONArray && b is JSONArray ->
            a.length() == b.length() &&
                (0 until a.length()).all { idx -> sameV2Json(a.opt(idx), b.opt(idx)) }
        a is Number && b is Number -> a.toString().toBigDecimal().compareTo(b.toString().toBigDecimal()) == 0
        else -> a == b
    }
