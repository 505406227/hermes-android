package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** Only the device id and acknowledgement state survive process death. No alias, calendar, position or token is persisted. */
internal class MobileRegistration internal constructor(
    private val prefs: SharedPreferences,
    profile: String,
    private val previous: Boolean,
    private val original: PhoneProfileAccess? = null,
) {
    constructor(
        context: Context,
        scope: AccountStorageScope,
        profile: String,
        previous: Boolean,
        original: PhoneProfileAccess? = null,
    ) : this(
        context.applicationContext.accountPreferences("calendar_registration", scope.identity),
        profile,
        previous,
        original,
    )

    private val key = if (previous) "previous:$profile" else "current:$profile"
    val retired: Boolean get() = prefs.getString("$key:state", null) in setOf("retired", "repairing")
    val registered: Boolean get() = prefs.getString("$key:state", null) == "registered"
    val incompletePairing: Boolean get() = !previous && prefs.getString("$key:state", null) == "registration"
    val paused: Boolean get() = !previous && registered && prefs.getBoolean("$key:paused", false)
    val sessionEpoch: Long get() = if (previous) 0L else prefs.getLong("$key:stop_epoch", 0L)
    val deviceId: String? get() = prefs.getString(key, null)?.takeUnless { retired }
    val activeDeviceId: String? get() = prefs.getString(key, null)?.takeIf { registered }
    val withdrawn: Boolean get() = prefs.getString("$key:state", null) == "withdrawn"
    val withdrawalPending: Boolean get() = prefs.getString("$key:state", null) in setOf("withdrawal", "temporary")
    val hasPendingReceipts: Boolean get() = !previous && prefs.contains("$key:pending")

    fun pendingReceiptIds(): List<String> =
        if (previous) {
            emptyList()
        } else {
            prefs
                .getString("$key:pending", null)
                ?.lines()
                .orEmpty()
                .map { it.substringBefore(':').trim() }
                .filter(String::isNotBlank)
        }

    val status: String?
        get() =
            when (prefs.getString("$key:state", null)) {
                "retired", "repairing" ->
                    if (prefs.getBoolean("$key:retired_unverified", false)) {
                        "原 Bot 的本机授权已停用，旧任务结果和服务器登记未确认。请手动重新配对。"
                    } else {
                        "原 Bot 的本机授权已停用，服务器登记未确认。请手动重新配对并重新开启权限。"
                    }
                "withdrawal" ->
                    if (previous) {
                        "未能确认旧版共享是否已撤销，请重试。"
                    } else {
                        "本机授权和共享目录已停用，但尚未确认服务器撤销。手机不会自动恢复授权，联网后请重试确认。"
                    }
                "temporary" -> "上次临时登记尚未确认撤销，请先撤销。手机不会继续执行请求。"
                "withdrawn" ->
                    if (previous) null else "已永久撤销此 Bot 的手机授权。如需继续使用，请手动重新配对，权限会从空开始。"
                "registration" -> "上次配对尚未确认，本机不会自动启用授权。可重新配对或永久撤销。"
                "registered" ->
                    if (!previous && paused) {
                        "已暂停接收，授权设置已保留。点击恢复接收后才会继续响应。"
                    } else {
                        "本机已配对，当前未在接收申请。"
                    }
                else -> null
            }

    fun prepare(
        id: String,
        withdrawing: Boolean,
        resetting: Boolean = false,
    ) = synchronized(prefs) {
        check(original?.current != false)
        require(!previous || withdrawing)
        check(!resetting || !previous && !withdrawing)
        if (retired && !resetting) throw MobileSetupProblem("原 Bot 的本机授权已停用，请先重新配对。", SharingAvailability.Denied)
        if (withdrawn && !resetting) throw MobileSetupProblem("已撤销此 Bot 的手机授权，请先手动重新配对。", SharingAvailability.Denied)
        if ((!resetting && deviceId?.let { it != id } == true) || (withdrawing && !previous && deviceId == null)) {
            throw MissingMobileBinding()
        }
        check(withdrawing || !withdrawalPending)
        val nextState =
            when {
                withdrawing -> "withdrawal"
                resetting && retired -> "repairing"
                else -> "registration"
            }
        persist(id, nextState)
    }

    fun acknowledge(
        id: String,
        withdrawn: Boolean,
        beforeActivate: () -> Unit = {},
    ) = synchronized(prefs) {
        check(original?.current != false)
        check(prefs.getString(key, null) == id)
        val state = prefs.getString("$key:state", null)
        check(if (withdrawn) state == "withdrawal" else state in setOf("registration", "repairing"))
        if (!withdrawn) beforeActivate()
        check(original?.current != false)
        persist(id, if (withdrawn) "withdrawn" else "registered")
    }

    /** Mark before publishing a write scope. Process death can never silently restore it. */
    fun temporary(id: String) =
        synchronized(prefs) {
            check(original?.current != false)
            check(!previous && deviceId == id && prefs.getString("$key:state", null) == "registration")
            persist(id, "temporary")
        }

    fun setPaused(value: Boolean) =
        synchronized(prefs) {
            check(!previous)
            if (!registered) return@synchronized
            if (prefs.getBoolean("$key:paused", false) == value) return@synchronized
            val updates = mutableMapOf<String, Any?>("$key:paused" to value.takeIf { it })
            if (value) {
                updates["$key:stop_epoch"] = sessionEpoch + 1L
            }
            check(prefs.commitOrRestore(updates))
            notifyChanged()
        }

    /** User-confirmed dismissal of unverified receipts after manual check on device; never replays requests. */
    fun acknowledgeUnverifiedReceipts(): List<String> =
        synchronized(prefs) {
            check(!previous)
            val ids = pendingReceiptIds()
            if (ids.isEmpty()) return@synchronized emptyList()
            check(prefs.commitOrRestore(mapOf("$key:pending" to null)))
            notifyChanged()
            ids
        }

    private fun persist(
        id: String,
        state: String,
    ) {
        val updates = mutableMapOf<String, Any?>(key to id, "$key:state" to state)
        if (!previous) {
            if (state in setOf("registered", "withdrawal", "withdrawn")) {
                updates["$key:paused"] = null
            }
            if (state in setOf("withdrawal", "withdrawn", "retired", "repairing", "temporary")) {
                updates["$key:stop_epoch"] = sessionEpoch + 1L
            }
            if (state == "registered") {
                updates["$key:retired_unverified"] = null
            }
        }
        check(prefs.commitOrRestore(updates))
        notifyChanged()
    }

    internal companion object {
        private val changes = MutableStateFlow(0L)
        val revision: StateFlow<Long> = changes.asStateFlow()

        fun notifyChanged() {
            changes.value = changes.value + 1L
        }

        fun markPaused(
            context: Context,
            accountIdentity: String,
            profile: String,
            paused: Boolean,
        ) {
            val prefs = context.applicationContext.accountPreferences("calendar_registration", accountIdentity)
            val key = "current:$profile"
            synchronized(prefs) {
                if (prefs.getString("$key:state", null) != "registered") return
                if (prefs.getBoolean("$key:paused", false) == paused) return
                val updates = mutableMapOf<String, Any?>("$key:paused" to paused.takeIf { it })
                if (paused) {
                    updates["$key:stop_epoch"] = prefs.getLong("$key:stop_epoch", 0L) + 1L
                }
                check(prefs.commitOrRestore(updates))
            }
            notifyChanged()
        }
    }
}

internal fun resolveActiveMobileGrantSubject(
    context: Context,
    api: Api,
    dashboardAccount: DashboardAccount?,
    profile: String?,
): MobileGrantSubject? {
    val storage = dashboardAccount?.storage ?: return null
    val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val activeDeviceId =
        runCatching { MobileRegistration(context, storage, cleanProfile, previous = false).activeDeviceId }
            .getOrNull()
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return null
    return MobileGrantSubject(
        serverOrigin = api.origin.toString().trimEnd('/'),
        accountIdentity = storage.identity,
        deviceId = activeDeviceId,
        botProfile = cleanProfile,
    )
}

internal fun getLocalScreenControlDeviceIdIfPresent(
    prefs: SharedPreferences,
    profile: String,
): String? {
    val cleanProfile = profile.trim().takeIf(String::isNotEmpty) ?: return null
    return synchronized(prefs) {
        prefs.getString("device:$cleanProfile", null)?.trim()?.takeIf(String::isNotEmpty)
    }
}

internal fun getOrCreateLocalScreenControlDeviceId(
    prefs: SharedPreferences,
    profile: String,
    idFactory: () -> String = { UUID.randomUUID().toString() },
): String {
    val cleanProfile = profile.trim()
    require(cleanProfile.isNotEmpty()) { "profile must not be blank" }
    return synchronized(prefs) {
        val existing = prefs.getString("device:$cleanProfile", null)?.trim()?.takeIf(String::isNotEmpty)
        if (existing != null) return@synchronized existing
        val created = idFactory().trim()
        require(created.isNotEmpty()) { "generated device id must not be blank" }
        check(prefs.commitOrRestore(mapOf("device:$cleanProfile" to created)))
        created
    }
}

internal fun primaryScreenControlSubject(
    serverOrigin: String,
    accountIdentity: String,
    profile: String,
    activeV2DeviceId: String?,
    localDeviceIdProvider: () -> String,
): MobileGrantSubject {
    val cleanOrigin = serverOrigin.trim().trimEnd('/')
    val cleanProfile = profile.trim()
    val deviceId =
        activeV2DeviceId?.trim()?.takeIf(String::isNotEmpty)
            ?: localDeviceIdProvider().trim()
    return MobileGrantSubject(
        serverOrigin = cleanOrigin,
        accountIdentity = accountIdentity,
        deviceId = deviceId,
        botProfile = cleanProfile,
    )
}

internal fun resolveScreenControlSubjectPair(
    serverOrigin: String,
    accountIdentity: String,
    profile: String,
    activeV2DeviceId: String?,
    localDeviceId: String?,
): List<MobileGrantSubject> {
    val cleanOrigin = serverOrigin.trim().trimEnd('/')
    val cleanProfile = profile.trim().takeIf(String::isNotEmpty) ?: return emptyList()
    if (cleanOrigin.isEmpty() || accountIdentity.isBlank()) return emptyList()
    return listOfNotNull(
        activeV2DeviceId?.trim()?.takeIf(String::isNotEmpty),
        localDeviceId?.trim()?.takeIf(String::isNotEmpty),
    ).distinct().map { id ->
        MobileGrantSubject(
            serverOrigin = cleanOrigin,
            accountIdentity = accountIdentity,
            deviceId = id,
            botProfile = cleanProfile,
        )
    }
}

internal fun resolveLocalScreenControlGrantSubject(
    context: Context,
    api: Api,
    dashboardAccount: DashboardAccount?,
    profile: String?,
    createIfMissing: Boolean = true,
): MobileGrantSubject? {
    val storage = dashboardAccount?.storage ?: return null
    val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val prefs = context.applicationContext.accountPreferences("screen_control_device", storage.identity)
    val deviceId =
        if (createIfMissing) {
            runCatching { getOrCreateLocalScreenControlDeviceId(prefs, cleanProfile) }.getOrNull()
        } else {
            runCatching { getLocalScreenControlDeviceIdIfPresent(prefs, cleanProfile) }.getOrNull()
        } ?: return null
    return MobileGrantSubject(
        serverOrigin = api.origin.toString().trimEnd('/'),
        accountIdentity = storage.identity,
        deviceId = deviceId,
        botProfile = cleanProfile,
    )
}

/**
 * Resolves the active screen-control grant subject for `(server, account, bot)`:
 * reuses V2 `activeDeviceId` when paired, otherwise falls back to a stable per-account local UUID
 * so `允许操控手机` works in both local and remote modes with zero V2 pairing prerequisite.
 */
internal fun resolveScreenControlGrantSubject(
    context: Context,
    api: Api,
    dashboardAccount: DashboardAccount?,
    profile: String?,
): MobileGrantSubject? {
    resolveActiveMobileGrantSubject(context, api, dashboardAccount, profile)?.let { return it }
    return resolveLocalScreenControlGrantSubject(context, api, dashboardAccount, profile, createIfMissing = true)
}

/**
 * Returns every screen-control grant subject associated with `(server, account, bot)`:
 * the active V2 paired subject (if any) and the local fallback subject (if already allocated).
 * Used so turning `允许操控手机` OFF revokes both and sync never misses an earlier grant.
 */
internal fun resolveAllScreenControlGrantSubjects(
    context: Context,
    api: Api,
    dashboardAccount: DashboardAccount?,
    profile: String?,
): List<MobileGrantSubject> {
    val storage = dashboardAccount?.storage ?: return emptyList()
    val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty) ?: return emptyList()
    val v2Id =
        runCatching { MobileRegistration(context, storage, cleanProfile, previous = false).activeDeviceId }
            .getOrNull()
    val localPrefs = context.applicationContext.accountPreferences("screen_control_device", storage.identity)
    val localId = runCatching { getLocalScreenControlDeviceIdIfPresent(localPrefs, cleanProfile) }.getOrNull()
    return resolveScreenControlSubjectPair(
        serverOrigin = api.origin.toString().trimEnd('/'),
        accountIdentity = storage.identity,
        profile = cleanProfile,
        activeV2DeviceId = v2Id,
        localDeviceId = localId,
    )
}
