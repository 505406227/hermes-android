package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Upstream Hermes 1.0.8 auto-archive presets (`apps/desktop/src/app/settings/auto-archive.ts`).
 * Any positive custom value already saved on the server or entered by the user is preserved alongside these presets.
 */
internal val AUTO_ARCHIVE_PRESET_DAYS: List<Int> = listOf(1, 3, 7, 14, 30, 90)
internal const val DEFAULT_AUTO_ARCHIVE_DAYS: Int = 3
internal const val MAX_CUSTOM_AUTO_ARCHIVE_DAYS: Int = 3650
private const val SECONDS_PER_DAY: Long = 86_400L

internal fun List<DirectorySession>.autoArchiveFor(
    profile: String,
    allowed: (String) -> Boolean,
): List<DirectorySession> =
    filter { session ->
        session.sessionId.sessionProfile() == profile &&
            session.storedSessionId.sessionProfile() == profile &&
            allowed(session.sessionId.rawSessionId()) &&
            allowed(session.storedSessionId.rawSessionId())
    }

internal enum class AutoArchiveConfigSource {
    Default,
    Cached,
    ServerShared,
}

@Immutable
internal data class AutoArchivePolicy(
    val enabled: Boolean = false,
    val inactiveDays: Int = DEFAULT_AUTO_ARCHIVE_DAYS,
    /** Pinned sessions are always exempt in Hermes `session_retention.run_auto_archive`. */
    val exemptPinned: Boolean = true,
    val source: AutoArchiveConfigSource = AutoArchiveConfigSource.Default,
) {
    init {
        require(inactiveDays > 0) { "自动归档天数必须大于 0" }
    }

    val isCustomDays: Boolean
        get() = inactiveDays !in AUTO_ARCHIVE_PRESET_DAYS

    /** Preserves any configured custom value outside [1, 3, 7, 14, 30, 90] in sorted order. */
    fun selectableDaysOptions(): List<Int> =
        if (inactiveDays in AUTO_ARCHIVE_PRESET_DAYS) {
            AUTO_ARCHIVE_PRESET_DAYS
        } else {
            (AUTO_ARCHIVE_PRESET_DAYS + inactiveDays).sorted()
        }

    /**
     * Estimate only. Hermes uses a strict last-activity cutoff, then applies lineage rules.
     * Running rows are counted separately in the phone estimate.
     */
    fun isStale(
        lastActiveAtSec: Long,
        nowEpochSec: Long,
        pinned: Boolean,
        alreadyArchived: Boolean,
        running: Boolean = false,
    ): Boolean {
        if (!enabled || alreadyArchived || running) return false
        if (exemptPinned && pinned) return false
        if (lastActiveAtSec <= 0L || nowEpochSec < lastActiveAtSec) return false
        return (nowEpochSec - lastActiveAtSec) > inactiveDays.toLong() * SECONDS_PER_DAY
    }

    fun previewEligibleSessions(
        sessions: List<DirectorySession>,
        nowEpochSec: Long,
    ): AutoArchivePreview {
        val eligibleIds = mutableListOf<String>()
        var pinnedExemptCount = 0
        var runningExemptCount = 0
        val preview = if (enabled) this else copy(enabled = true)
        for (session in sessions) {
            if (session.archived) continue
            val lastActive = session.lastActiveAt / 1000L // Directory times are epoch milliseconds.
            val overThreshold = preview.isStale(lastActive, nowEpochSec, pinned = false, alreadyArchived = session.archived)
            if (!overThreshold) continue
            // Preview shows all non-archived sessions over threshold (except pinned/running)
            // so users can inspect impact before toggling auto-archive on.
            when {
                session.running -> runningExemptCount++
                exemptPinned && session.pinned -> pinnedExemptCount++
                else -> eligibleIds.add(session.storedSessionId)
            }
        }
        return AutoArchivePreview(
            eligibleSessionIds = eligibleIds,
            pinnedExemptCount = pinnedExemptCount,
            runningExemptCount = runningExemptCount,
        )
    }

    fun encodeCache(): String =
        JSONObject()
            .put("auto_archive", enabled)
            .put("auto_archive_days", inactiveDays)
            .put("exempt_pinned", exemptPinned)
            .toString()

    companion object {
        fun decodeCache(raw: String?): AutoArchivePolicy? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val json = JSONObject(raw)
                val enabled = json.opt("auto_archive") == true
                val days = parsePositiveDays(json.opt("auto_archive_days")) ?: DEFAULT_AUTO_ARCHIVE_DAYS
                val exemptPinned = json.opt("exempt_pinned") != false
                AutoArchivePolicy(
                    enabled = enabled,
                    inactiveDays = days,
                    exemptPinned = exemptPinned,
                    source = AutoArchiveConfigSource.Cached,
                )
            }.getOrNull()
        }
    }
}

@Immutable
internal data class AutoArchivePreview(
    val eligibleSessionIds: List<String>,
    val pinnedExemptCount: Int,
    val runningExemptCount: Int,
) {
    val eligibleCount: Int
        get() = eligibleSessionIds.size
}

internal fun parsePositiveDays(raw: Any?): Int? =
    when (raw) {
        is Int -> raw.takeIf { it > 0 }
        is Long -> raw.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
        is Double -> raw.takeIf { it.isFinite() && it > 0.0 && it <= Int.MAX_VALUE }?.roundToInt()?.takeIf { it > 0 }
        is Number ->
            raw
                .toDouble()
                .takeIf { it.isFinite() && it > 0.0 && it <= Int.MAX_VALUE }
                ?.roundToInt()
                ?.takeIf { it > 0 }
        is String -> raw.trim().toDoubleOrNull()?.let { parsePositiveDays(it) }
        else -> null
    }

/**
 * Parses `sessions.auto_archive` and `sessions.auto_archive_days` from upstream `GET /api/config`
 * (supports top-level `sessions` as returned by `hermes_cli/web_routers/config_env.py:84` and
 * nested `config.sessions`). Always preserves existing custom positive day values.
 */
internal fun parseAutoArchiveFromConfig(json: JSONObject): AutoArchivePolicy {
    val sessions =
        json.optJSONObject("sessions")
            ?: json.optJSONObject("config")?.optJSONObject("sessions")
    val enabled = sessions?.opt("auto_archive") == true
    val days = parsePositiveDays(sessions?.opt("auto_archive_days")) ?: DEFAULT_AUTO_ARCHIVE_DAYS
    return AutoArchivePolicy(
        enabled = enabled,
        inactiveDays = days,
        exemptPinned = true,
        source = AutoArchiveConfigSource.ServerShared,
    )
}

/**
 * Builds the sparse deep-merge `ConfigUpdate` payload for `PUT /api/config`
 * (`hermes_cli/web_models.py:17`, `apps/desktop/src/app/settings/auto-archive.ts:85`).
 * Never echoes unrelated config keys.
 */
internal fun buildAutoArchivePatchBody(
    policy: AutoArchivePolicy,
    profile: String? = null,
): JSONObject {
    val sessions =
        JSONObject()
            .put("auto_archive", policy.enabled)
            .put("auto_archive_days", policy.inactiveDays)
    val config = JSONObject().put("sessions", sessions)
    return JSONObject().put("config", config).apply {
        val cleanProfile = profile?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanProfile != null) put("profile", cleanProfile)
    }
}

internal interface AutoArchivePolicyStorage {
    fun getString(key: String): String?

    fun commitFields(fields: Map<String, Any?>): Boolean
}

internal class SharedPrefsAutoArchiveStorage(
    private val prefs: SharedPreferences,
) : AutoArchivePolicyStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun commitFields(fields: Map<String, Any?>): Boolean = prefs.commitOrRestore(fields)
}

internal class InMemoryAutoArchiveStorage : AutoArchivePolicyStorage {
    private val map = linkedMapOf<String, String>()

    override fun getString(key: String): String? = map[key]

    override fun commitFields(fields: Map<String, Any?>): Boolean {
        for ((k, v) in fields) {
            if (v == null) map.remove(k) else map[k] = v.toString()
        }
        return true
    }
}

/**
 * Per-account, per-profile local cache for shared auto-archive settings so settings screens
 * render immediately offline and never leak policies across accounts/servers.
 */
internal class AutoArchivePolicyStore(
    private val storage: AutoArchivePolicyStorage,
) {
    constructor(context: Context, accountKey: String) : this(
        SharedPrefsAutoArchiveStorage(context.applicationContext.accountPreferences("auto_archive_policy", accountKey)),
    )

    private fun key(profile: String?): String = "p:" + phoneTextDigest(profile?.trim().orEmpty().ifEmpty { "__default__" })

    fun load(profile: String? = null): AutoArchivePolicy? = AutoArchivePolicy.decodeCache(storage.getString(key(profile)))

    fun save(
        policy: AutoArchivePolicy,
        profile: String? = null,
    ): Boolean = storage.commitFields(mapOf(key(profile) to policy.encodeCache()))

    fun clear(profile: String? = null): Boolean = storage.commitFields(mapOf(key(profile) to null))
}

internal interface AutoArchiveConfigGateway {
    suspend fun read(profile: String?): AutoArchivePolicy

    suspend fun save(
        policy: AutoArchivePolicy,
        profile: String?,
    ): AutoArchivePolicy
}

/**
 * Real HTTP client syncing shared `sessions.auto_archive` / `sessions.auto_archive_days`
 * with upstream `GET /api/config` and `PUT /api/config`.
 */
internal class AutoArchiveConfigClient(
    private val base: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
    private val generation: () -> Long = { 0L },
    private val authorize: (String?, Boolean) -> Unit = { _, _ -> },
    private val epoch: () -> Long = { 0L },
) : AutoArchiveConfigGateway {
    private val readHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    private val writeHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    private fun guard(
        profile: String?,
        owner: NativeAccountIdentity,
        gen: Long,
        writing: Boolean,
    ): NativeWriteGuard {
        val route = epoch()
        return NativeWriteGuard {
            if (identity() != owner || generation() != gen) throw ApiException("登录状态已更改", 401)
            if (epoch() != route) throw ApiException("网络已变化。请重新读取设置。", 412)
            authorize(profile, writing)
        }
    }

    override suspend fun read(profile: String?): AutoArchivePolicy {
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        val gen = generation()
        val cleanProfile = validateProfile(profile)
        val check = guard(cleanProfile, owner, gen, writing = false)
        check.verify()
        val urlBuilder =
            requireNotNull(base.resolve("/api/config"))
                .newBuilder()
                .addQueryParameter("include_defaults", "true")
        if (cleanProfile != null) urlBuilder.addQueryParameter("profile", cleanProfile)
        val request =
            Request
                .Builder()
                .url(urlBuilder.build())
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, check)
                .build()
        val json = executeJson(request, owner, gen, isWrite = false)
        check.verify()
        val sessions = json.optJSONObject("sessions") ?: json.optJSONObject("config")?.optJSONObject("sessions")
        val days = sessions?.opt("auto_archive_days")
        val positiveDays = parsePositiveDays(days)
        if (sessions?.opt("auto_archive") !is Boolean ||
            positiveDays == null ||
            positiveDays.toDouble() != days?.toString()?.toDoubleOrNull() ||
            json.has("profile") &&
            json.opt("profile") != cleanProfile
        ) {
            throw ApiException("尚未核对这个 Bot 的自动归档设置。请重新读取。", 502)
        }
        return parseAutoArchiveFromConfig(json)
    }

    override suspend fun save(
        policy: AutoArchivePolicy,
        profile: String?,
    ): AutoArchivePolicy {
        val owner = identity() ?: throw ApiException("请重新登录", 401)
        val gen = generation()
        val cleanProfile = validateProfile(profile)
        val urlBuilder =
            requireNotNull(base.resolve("/api/config"))
                .newBuilder()
                .addQueryParameter("preserve_language", "true")
        if (cleanProfile != null) urlBuilder.addQueryParameter("profile", cleanProfile)
        val payloadBytes = buildAutoArchivePatchBody(policy, cleanProfile).toString().toByteArray(Charsets.UTF_8)
        val body = OneShotRequestBody(payloadBytes, "application/json; charset=utf-8".toMediaType())
        val guard = guard(cleanProfile, owner, gen, writing = true)
        val request =
            Request
                .Builder()
                .url(urlBuilder.build())
                .put(body)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, guard)
                .build()
        guard.verify()
        var sent = false
        try {
            val reply = executeJson(request, owner, gen, isWrite = true)
            sent = true
            guard.verify()
            if (reply.opt("ok") != true || reply.has("profile") && reply.opt("profile") != cleanProfile) {
                throw ApiException("未收到有效的保存回执。", 502, maybeAccepted = true)
            }
            val saved = read(cleanProfile)
            guard.verify()
            if (saved.enabled != policy.enabled || saved.inactiveDays != policy.inactiveDays) {
                throw ApiException("服务器设置与此次修改不一致。请重新读取。", 412, maybeAccepted = true)
            }
            return saved
        } catch (failure: ApiException) {
            if (sent || failure.maybeAccepted || failure.httpCode >= 500) {
                throw ApiException("未确认自动归档设置。请重新读取后核对。", failure.httpCode, maybeAccepted = true)
            }
            throw failure
        }
    }

    private fun validateProfile(profile: String?): String? =
        profile?.trim()?.takeIf { it.isNotEmpty() }?.also {
            require(nativeProfileName.matches(it) && it != "current" && it != "all") { "Bot 名称格式无效" }
        }

    private suspend fun executeJson(
        request: Request,
        owner: NativeAccountIdentity,
        expectedGeneration: Long,
        isWrite: Boolean,
    ): JSONObject =
        suspendCancellableCoroutine { continuation ->
            val transport = if (isWrite) writeHttp else readHttp
            val call = transport.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(
                            Result.failure(
                                ApiException(
                                    "暂时无法连接服务器同步自动归档设置",
                                    503,
                                    retryable = true,
                                    maybeAccepted = isWrite,
                                ),
                            ),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (it.code != 200) {
                                        throw when (it.code) {
                                            401 -> ApiException("登录已过期，请重新登录", 401)
                                            403 -> ApiException("当前账号无权修改自动归档设置", 403)
                                            404, 405 -> ApiException("当前服务器不支持共享自动归档配置", it.code)
                                            409 -> ApiException("服务器配置由管理员托管，当前为只读", 409)
                                            else -> ApiException("同步自动归档设置失败", it.code, retryable = true)
                                        }
                                    }
                                    val parsed = it.readCapabilityJson() as? JSONObject ?: throw ApiException("配置数据格式无效", 502)
                                    if (identity() != owner || generation() != expectedGeneration) {
                                        throw ApiException("登录状态已更改", 401)
                                    }
                                    parsed
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("配置数据格式无效", 502)
                                    is IOException -> throw ApiException("暂时无法连接服务器同步自动归档设置", 503, retryable = true)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
}

@Immutable
internal data class AutoArchiveUiState(
    val policy: AutoArchivePolicy = AutoArchivePolicy(),
    val loading: Boolean = false,
    val saving: Boolean = false,
    val readOnly: Boolean = false,
    val unsupported: Boolean = false,
    val error: String? = null,
)

/**
 * Manages shared auto-archive config reads/writes with monotonic sequence guards
 * (slow responses can never overwrite newer user edits) and optimistic rollback on failure.
 */
internal class AutoArchivePolicyController(
    private val store: AutoArchivePolicyStore,
    private val gateway: AutoArchiveConfigGateway,
    private val profile: String? = null,
    private val current: () -> Boolean = { true },
    private val epoch: () -> Long = { 0L },
    private val unauthorized: () -> Unit = {},
) {
    var state by mutableStateOf(
        AutoArchiveUiState(
            policy = store.load(profile) ?: AutoArchivePolicy(),
        ),
    )
        private set

    private var lastConfirmedPolicy: AutoArchivePolicy = state.policy
    private var sequence: Long = 0L

    suspend fun refresh(): AutoArchiveUiState {
        if (state.saving || !current()) return state
        val remote = gateway
        val route = epoch()
        val reqSeq = ++sequence
        state = state.copy(loading = true, error = null)
        return try {
            val fresh = remote.read(profile)
            if (reqSeq == sequence && current() && route == epoch()) {
                lastConfirmedPolicy = fresh
                store.save(fresh, profile)
                state =
                    AutoArchiveUiState(
                        policy = fresh,
                        loading = false,
                        saving = false,
                        readOnly = false,
                        unsupported = false,
                        error = null,
                    )
            } else if (reqSeq == sequence) {
                state = state.copy(loading = false, error = "连接已变化。请重新读取。")
            }
            state
        } catch (cancel: CancellationException) {
            if (reqSeq == sequence) state = state.copy(loading = false, error = "读取已停止。请重试。")
            throw cancel
        } catch (error: ApiException) {
            if (reqSeq == sequence && current()) {
                if (error.httpCode == 401) unauthorized()
                state =
                    state.copy(
                        loading = false,
                        readOnly = error.httpCode in setOf(403, 409),
                        unsupported = error.httpCode in setOf(404, 405),
                        error = error.message ?: "无法读取自动归档设置",
                    )
            }
            state
        } catch (_: Exception) {
            if (reqSeq == sequence) {
                state = state.copy(loading = false, error = "暂时无法读取自动归档设置")
            }
            state
        }
    }

    suspend fun update(
        enabled: Boolean,
        inactiveDays: Int,
    ): Boolean {
        if (state.saving || !current() || lastConfirmedPolicy.source != AutoArchiveConfigSource.ServerShared) return false
        val route = epoch()
        val reviewed = lastConfirmedPolicy
        if (inactiveDays <= 0) {
            state = state.copy(error = "不活跃天数必须为正整数")
            return false
        }
        val candidate =
            state.policy.copy(
                enabled = enabled,
                inactiveDays = inactiveDays,
                exemptPinned = true,
            )
        val reqSeq = ++sequence
        state = state.copy(policy = candidate, loading = false, saving = true, error = null)
        return try {
            // Original Hermes has no conditional PUT. Refuse a known concurrent change before writing.
            val latest = gateway.read(profile)
            if (reqSeq != sequence || !current() || epoch() != route || latest != reviewed) {
                throw ApiException("归档设置或连接已变化。请重新读取后再修改。", 412)
            }
            val confirmed = gateway.save(candidate, profile)
            if (reqSeq == sequence && current() && epoch() == route) {
                lastConfirmedPolicy = confirmed
                store.save(confirmed, profile)
                state = state.copy(policy = confirmed, saving = false, readOnly = false, error = null)
                true
            } else {
                state = state.copy(policy = reviewed, saving = false, error = "未确认修改。请重新读取后核对。")
                false
            }
        } catch (cancel: CancellationException) {
            if (reqSeq == sequence) state = state.copy(policy = reviewed, saving = false, error = "未确认修改。请重新读取后核对。")
            throw cancel
        } catch (error: ApiException) {
            if (reqSeq == sequence && current()) {
                if (error.httpCode == 401) unauthorized()
                state =
                    state.copy(
                        policy = lastConfirmedPolicy,
                        saving = false,
                        readOnly = error.httpCode in setOf(403, 409),
                        unsupported = error.httpCode in setOf(404, 405),
                        error = error.message ?: "自动归档设置未能保存",
                    )
            }
            false
        } catch (_: Exception) {
            if (reqSeq == sequence) {
                state = state.copy(policy = lastConfirmedPolicy, saving = false, error = "未确认自动归档设置。请重新读取后核对。")
            }
            false
        }
    }
}
