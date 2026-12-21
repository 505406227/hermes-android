package app.hermes.android

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal const val DEVICE_HEADER = "X-Hermes-Mobile-Device-Token"
private val mobileId = Regex("[A-Za-z0-9_-]{1,96}")
private val mobileLease = Regex("[A-Za-z0-9_-]{32}")

internal fun supportsMobileActions(version: String) = version == "2.0.3" || version == "2.0.4"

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

    init {
        require(nativeProfileName.matches(profile) && profile !in setOf("current", "all"))
    }

    suspend fun setup(): String {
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
    }

    /** The connector's pairing belongs to the server install. Never request its key or change its pairing. */
    suspend fun pushConfiguration(): ServerPushConfiguration = parseServerPushConfiguration(send("pair"))

    suspend fun pushTarget(): RelayTarget {
        if (setup() !in setOf("2.0.3", "2.0.4")) {
            throw MobileSetupProblem("此连接器版本仅支持查看配置。登记提醒需 2.0.3 或 2.0.4。", SharingAvailability.UnverifiedVersion)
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
        val rows = send("devices/${binding.id}/pending", token = binding.token).getJSONArray("requests")
        require(rows.length() <= 4)
        val seen = mutableSetOf<String>()
        return List(rows.length()) {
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

    private suspend fun send(
        path: String,
        body: JSONObject? = null,
        token: String? = null,
    ): JSONObject =
        suspendCancellableCoroutine { continuation ->
            val check =
                NativeWriteGuard {
                    continuation.context.ensureActive()
                    check(api.identity == owner && generation == api.nativeGateway.authenticationGeneration)
                    guard()
                }
            val url = base.newBuilder().addPathSegments(path)
            if (path != "setup") url.addQueryParameter("profile", profile)
            val request = Request.Builder().url(url.build()).tag(NativeWriteGuard::class.java, check)
            val payload = body?.toString()?.toRequestBody("application/json".toMediaType())
            if (token != null) {
                request.header(DEVICE_HEADER, token).post(payload ?: ByteArray(0).toRequestBody())
            } else if (payload != null) {
                request.put(payload)
            }

            val call = http.newCall(request.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) = continuation.resumeWith(Result.failure(e))

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        continuation.resumeWith(
                            runCatching {
                                response.use {
                                    if (it.code != 200) throw ApiException("连接器请求失败", it.code)
                                    check.verify()
                                    it.readCapabilityJson() as JSONObject
                                }
                            },
                        )
                    }
                },
            )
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
