package app.hermes.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val UPSTREAM_CONNECTOR_PROTOCOL_VERSION = 2
internal const val UPSTREAM_MAX_RESULT_BYTES = 128_000
internal const val UPSTREAM_MAX_ARGUMENTS_BYTES = 16_000
internal const val UPSTREAM_LEASE_SECONDS = 35L
internal const val MAX_EXECUTION_LEDGER_ENTRIES = 250
internal const val REVOKED_REQUEST_TOMBSTONE_TTL_MS = 48L * 3_600_000L
internal const val MAX_REVOKED_REQUEST_TOMBSTONES = 512
internal const val SESSION_BOUND_TASK_PREFIX = "session:"

internal val UPSTREAM_CONNECTOR_GRANTS =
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

internal val UPSTREAM_HEALTH_WRITE_METRICS =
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

internal val UPSTREAM_HEALTH_READ_ONLY_METRICS =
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

internal val UPSTREAM_HEALTH_ALL_METRICS = UPSTREAM_HEALTH_WRITE_METRICS + UPSTREAM_HEALTH_READ_ONLY_METRICS
internal val ANDROID_HEALTH_CONNECT_METRICS = UPSTREAM_HEALTH_ALL_METRICS - "stand_minutes"
internal val UPSTREAM_CONTACT_FIELDS = setOf("phone", "email", "birthday", "address")
internal val UPSTREAM_CONNECTOR_FEATURES = setOf("reminders.update", "reminders.query")

/** Binds every grant strictly to (server, account, device, bot). Never shared across boundaries. */
internal data class MobileGrantSubject(
    val serverOrigin: String,
    val accountIdentity: String,
    val deviceId: String,
    val botProfile: String,
) {
    val normalizedOrigin: String = serverOrigin.trim().removeSuffix("/")

    init {
        require(normalizedOrigin.isNotBlank()) { "serverOrigin must not be blank" }
        require(accountIdentity.isNotBlank()) { "accountIdentity must not be blank" }
        require(deviceId.isNotBlank()) { "deviceId must not be blank" }
        require(botProfile.isNotBlank()) { "botProfile must not be blank" }
    }

    fun storageKey(): String = phoneTextDigest("grant-v2\u0000$normalizedOrigin\u0000$accountIdentity\u0000$deviceId\u0000$botProfile")

    fun matches(other: MobileGrantSubject): Boolean =
        normalizedOrigin == other.normalizedOrigin &&
            accountIdentity == other.accountIdentity &&
            deviceId == other.deviceId &&
            botProfile == other.botProfile

    fun toJson(): JSONObject =
        JSONObject()
            .put("server_origin", normalizedOrigin)
            .put("account_identity", accountIdentity)
            .put("device_id", deviceId)
            .put("bot_profile", botProfile)

    companion object {
        fun fromJson(json: JSONObject): MobileGrantSubject? =
            runCatching {
                MobileGrantSubject(
                    serverOrigin = json.getString("server_origin"),
                    accountIdentity = json.getString("account_identity"),
                    deviceId = json.getString("device_id"),
                    botProfile = json.getString("bot_profile"),
                )
            }.getOrNull()
    }
}

internal enum class MobileCapabilityChannel {
    /** Official hermes-mobile-app-connector v2.0.4 REST bridge (no task_id/session_id on wire). */
    CONNECTOR_V2,

    /** Independent WebSocket device bridge (PhoneBridge / PhoneFolder: 1 folder, 6 MiB, unlocked-only) & local SAF. */
    LOCAL_FILES_BRIDGE,

    /** Local Accessibility + WebSocket device bridge (PhoneAssistService / ScreenGuideSession; unlocked-only). */
    LOCAL_SCREEN_BRIDGE,

    /** Not exposed by connector v2.0.4 and has no active grant consumer on Android in this build. */
    UNAVAILABLE_IN_CURRENT_BUILD,
}

internal data class MobileCapabilityBackgroundPolicy(
    val supportsBackground: Boolean,
    val supportsScreenLocked: Boolean,
    val isSensitive: Boolean,
    val backgroundNote: String,
    val lockScreenNote: String,
)

internal enum class CapabilityAvailabilityState {
    AVAILABLE,
    LOCAL_ONLY_WITHOUT_V2,
    READ_ONLY_V202,
    CONNECTOR_UNAVAILABLE,
    NOT_OPEN_IN_BUILD,
}

internal enum class MobileCapability(
    val wireKey: String,
    val label: String,
    val description: String,
) {
    CALENDAR("calendar", "日历", "查询与创建日程"),
    REMINDERS("reminders", "提醒与倒计时", "管理提醒事项、定时闹钟与倒计时"),
    LOCATION("location", "位置", "按授权精度提供城市或精确位置"),
    CONTACTS("contacts", "联系人", "按指定字段查询联系人信息"),
    HEALTH("health", "健康与运动", "读取健康汇总或记录健康指标"),
    FILES("files", "手机文件与 Shell", "在授权文件夹内读写文件并运行终端命令"),
    NOTIFICATIONS("notifications", "通知与投递", "当前版本未开放此能力策略"),
    DEVICE_EXECUTION("device_execution", "屏幕与界面操控", "通过无障碍查看屏幕并在授权范围内点击、滑动与输入"),
    ;

    fun channel(): MobileCapabilityChannel =
        when (this) {
            CALENDAR,
            REMINDERS,
            LOCATION,
            CONTACTS,
            HEALTH,
            -> MobileCapabilityChannel.CONNECTOR_V2
            FILES -> MobileCapabilityChannel.LOCAL_FILES_BRIDGE
            DEVICE_EXECUTION -> MobileCapabilityChannel.LOCAL_SCREEN_BRIDGE
            NOTIFICATIONS -> MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD
        }

    fun supportsConnectorWire(): Boolean = channel() == MobileCapabilityChannel.CONNECTOR_V2

    companion object {
        fun fromWireKey(key: String): MobileCapability? = entries.firstOrNull { it.wireKey == key }
    }
}

internal fun isScreenControlOsPermissionGranted(): Boolean = PhoneAssistService.active != null

internal fun backgroundPolicyFor(capability: MobileCapability): MobileCapabilityBackgroundPolicy =
    when (capability) {
        MobileCapability.CALENDAR ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = true,
                supportsScreenLocked = true,
                isSensitive = false,
                backgroundNote = "离开应用后可按授权范围响应日历请求；Android 15 及以上系统对后台同步服务有 24 小时滚动窗口内累计 6 小时上限。",
                lockScreenNote = "需先开启后台执行；锁屏期间仅按上述最小日历范围响应，撤权后立即停止。",
            )
        MobileCapability.REMINDERS ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = true,
                supportsScreenLocked = true,
                isSensitive = false,
                backgroundNote = "离开应用后可响应本应用私有提醒与闹钟请求；Android 15 及以上系统对后台同步服务有 24 小时滚动窗口内累计 6 小时上限。",
                lockScreenNote = "需先开启后台执行；锁屏期间按本应用提醒范围响应，撤权后立即停止。",
            )
        MobileCapability.CONTACTS ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = true,
                supportsScreenLocked = true,
                isSensitive = true,
                backgroundNote = "联系人属敏感个人数据，离开应用后仅返回已勾选字段；Android 15 及以上系统对后台同步服务有 24 小时滚动窗口内累计 6 小时上限。",
                lockScreenNote = "需先开启后台执行；允许锁屏查询联系人属高敏感设置，请确认后再开启。",
            )
        MobileCapability.HEALTH ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = true,
                supportsScreenLocked = true,
                isSensitive = true,
                backgroundNote = "后台读取健康汇总需另授 Health Connect 后台读取权限；写入通常受系统前台限制，且 Android 15 及以上系统对后台同步服务有 24 小时滚动窗口内累计 6 小时上限。",
                lockScreenNote = "需先开启后台执行并授予 Health Connect 后台读取权限；健康数据属高敏感信息，请谨慎开启。",
            )
        MobileCapability.LOCATION ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = false,
                supportsScreenLocked = false,
                isSensitive = true,
                backgroundNote = "Android 14+ 后台定位需要后台定位权限与 location 前台服务，当前版本未申请，仅支持应用在前台且屏幕解锁时读取位置。",
                lockScreenNote = "锁屏定位在当前版本未开放，仅屏幕解锁且位于前台时响应。",
            )
        MobileCapability.FILES ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = false,
                supportsScreenLocked = false,
                isSensitive = true,
                backgroundNote = "手机文件走本机 WebSocket 通道（单文件夹、单文件 ≤ 6 MiB），不通过连接器后台服务运行。",
                lockScreenNote = "手机文件通道在锁屏时立即中断并撤销临时许可，不支持锁屏执行。",
            )
        MobileCapability.DEVICE_EXECUTION ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = false,
                supportsScreenLocked = false,
                isSensitive = true,
                backgroundNote = "屏幕操控通过系统无障碍在屏幕解锁期间随当前前台应用生效，无需独立后台服务；锁屏或撤权后立即停止。",
                lockScreenNote = "屏幕操控在锁屏时立即中断并停止，不支持锁屏执行。",
            )
        MobileCapability.NOTIFICATIONS ->
            MobileCapabilityBackgroundPolicy(
                supportsBackground = false,
                supportsScreenLocked = false,
                isSensitive = true,
                backgroundNote = "当前版本未开放此能力授权策略。",
                lockScreenNote = "当前版本未开放此能力授权策略。",
            )
    }

/**
 * `DURING_TASK` is ONLY offered when the channel carries and enforces a reliable task identity
 * (including automatic `revokeTask` teardown). Upstream `hermes-mobile-app-connector` v2.0.4 has
 * no `task_id`/`session_id` fields on claimed requests, so connector capabilities must disable it.
 */
internal fun supportsDuringTaskDuration(
    capability: MobileCapability,
    verifiedTaskId: String?,
    hostProvidesTaskLifecycle: Boolean = false,
): Boolean =
    hostProvidesTaskLifecycle &&
        (
            capability.channel() == MobileCapabilityChannel.LOCAL_FILES_BRIDGE ||
                capability.channel() == MobileCapabilityChannel.LOCAL_SCREEN_BRIDGE
        ) &&
        !verifiedTaskId.isNullOrBlank()

internal fun resolveCapabilityAvailability(
    capability: MobileCapability,
    connectorAvailability: SharingAvailability?,
): CapabilityAvailabilityState =
    when (capability.channel()) {
        MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD ->
            CapabilityAvailabilityState.NOT_OPEN_IN_BUILD
        MobileCapabilityChannel.LOCAL_FILES_BRIDGE,
        MobileCapabilityChannel.LOCAL_SCREEN_BRIDGE,
        ->
            when (connectorAvailability) {
                null,
                SharingAvailability.Ready,
                -> CapabilityAvailabilityState.AVAILABLE
                else -> CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2
            }
        MobileCapabilityChannel.CONNECTOR_V2 ->
            when (connectorAvailability) {
                null,
                SharingAvailability.Ready,
                -> CapabilityAvailabilityState.AVAILABLE
                SharingAvailability.ReadOnly ->
                    if (capability == MobileCapability.CALENDAR || capability == MobileCapability.LOCATION) {
                        CapabilityAvailabilityState.READ_ONLY_V202
                    } else {
                        CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE
                    }
                SharingAvailability.NotSupported,
                SharingAvailability.Incompatible,
                SharingAvailability.UnverifiedVersion,
                -> CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE
                SharingAvailability.Starting,
                SharingAvailability.InvalidScope,
                SharingAvailability.Unlisted,
                SharingAvailability.LoginRequired,
                SharingAvailability.Denied,
                SharingAvailability.RateLimited,
                SharingAvailability.ServerBusy,
                SharingAvailability.Offline,
                -> CapabilityAvailabilityState.AVAILABLE
            }
    }

/**
 * Produces a sanitized [MobileCapabilityGrant] from editor inputs:
 * - Refuses permitting grants for unavailable capabilities (`NOTIFICATIONS`).
 * - Strips all operations, data scope, overrides, confirmation mode, and background/lockscreen
 *   flags when saving `DENY` so rejected rules never retain or pass on stale selections.
 * - Refuses `DURING_TASK` unless [supportsDuringTaskDuration] is true (never silently substitutes
 *   `PERSISTENT_UNTIL_REVOKED`).
 * - Enforces `allowScreenLocked` strictly requires `allowBackground` AND capability support.
 */
internal fun supportedOperationsFor(capability: MobileCapability): List<MobileOperationType> =
    supportedOperationsFor(capability, localCalendarHandlerEnabled = false)

internal fun supportedOperationsFor(
    capability: MobileCapability,
    localCalendarHandlerEnabled: Boolean,
): List<MobileOperationType> =
    when (capability) {
        MobileCapability.CALENDAR ->
            if (localCalendarHandlerEnabled) {
                listOf(
                    MobileOperationType.READ,
                    MobileOperationType.CREATE,
                    MobileOperationType.UPDATE,
                    MobileOperationType.DELETE,
                )
            } else {
                listOf(MobileOperationType.READ, MobileOperationType.CREATE)
            }
        MobileCapability.REMINDERS ->
            listOf(
                MobileOperationType.READ,
                MobileOperationType.CREATE,
                MobileOperationType.UPDATE,
                MobileOperationType.DELETE,
            )
        MobileCapability.LOCATION -> listOf(MobileOperationType.READ)
        MobileCapability.CONTACTS -> listOf(MobileOperationType.READ)
        MobileCapability.HEALTH -> listOf(MobileOperationType.READ, MobileOperationType.CREATE)
        MobileCapability.FILES ->
            listOf(
                MobileOperationType.READ,
                MobileOperationType.CREATE,
                MobileOperationType.UPDATE,
                MobileOperationType.EXECUTE,
            )
        MobileCapability.DEVICE_EXECUTION -> listOf(MobileOperationType.READ, MobileOperationType.EXECUTE)
        MobileCapability.NOTIFICATIONS -> emptyList()
    }

internal fun buildSanitizedEditorGrant(
    grantId: String = UUID.randomUUID().toString(),
    subject: MobileGrantSubject,
    capability: MobileCapability,
    duration: MobileGrantDuration,
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    confirmationMode: MobileConfirmationMode,
    operationConfirmationOverrides: Map<MobileOperationType, MobileConfirmationMode> = emptyMap(),
    allowBackground: Boolean = false,
    allowScreenLocked: Boolean = false,
    nowWallMs: Long,
    customDurationMs: Long? = null,
    boundTaskId: String? = null,
    boundSessionId: String? = null,
    hostProvidesTaskLifecycle: Boolean = false,
    localCalendarHandlerEnabled: Boolean = false,
): MobileCapabilityGrant? {
    if (capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD) {
        return null
    }
    if (duration == MobileGrantDuration.DENY) {
        return MobileCapabilityGrant(
            grantId = grantId,
            subject = subject,
            capability = capability,
            allowedOperations = emptySet(),
            dataScope = MobileDataScope(),
            confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
            operationConfirmationOverrides = emptyMap(),
            duration = MobileGrantDuration.DENY,
            allowBackground = false,
            allowScreenLocked = false,
            createdAtWallMs = nowWallMs,
            expiresAtWallMs = null,
            customDurationMs = null,
            boundTaskId = null,
            boundSessionId = null,
        )
    }
    val validOps = selectedOperations.intersect(supportedOperationsFor(capability, localCalendarHandlerEnabled).toSet())
    if (validOps.isEmpty()) return null
    if (capability == MobileCapability.DEVICE_EXECUTION && duration == MobileGrantDuration.ONCE) {
        return null
    }
    if (duration == MobileGrantDuration.DURING_TASK &&
        !supportsDuringTaskDuration(capability, boundTaskId, hostProvidesTaskLifecycle)
    ) {
        return null
    }
    if (duration == MobileGrantDuration.TIMED_CUSTOM && (customDurationMs == null || customDurationMs <= 0L)) {
        return null
    }
    val bgPolicy = backgroundPolicyFor(capability)
    val effectiveBg = bgPolicy.supportsBackground && allowBackground
    val effectiveLocked = effectiveBg && bgPolicy.supportsScreenLocked && allowScreenLocked
    val sanitizedScope =
        when (capability) {
            MobileCapability.CALENDAR ->
                dataScope.copy(
                    calendarIds = if (dataScope.allCalendars) emptySet() else dataScope.calendarIds,
                )
            MobileCapability.REMINDERS ->
                dataScope.copy(
                    allowSystemReminders = false,
                )
            MobileCapability.LOCATION ->
                dataScope.copy(
                    locationPrecision = dataScope.locationPrecision,
                )
            MobileCapability.CONTACTS ->
                dataScope.copy(
                    contactFields = dataScope.contactFields.intersect(UPSTREAM_CONTACT_FIELDS),
                )
            MobileCapability.HEALTH ->
                dataScope.copy(
                    healthReadMetrics =
                        if (MobileOperationType.READ in validOps) {
                            dataScope.healthReadMetrics.intersect(ANDROID_HEALTH_CONNECT_METRICS)
                        } else {
                            emptySet()
                        },
                    healthWriteMetrics =
                        if (MobileOperationType.CREATE in validOps) {
                            dataScope.healthWriteMetrics.intersect(UPSTREAM_HEALTH_WRITE_METRICS)
                        } else {
                            emptySet()
                        },
                )
            MobileCapability.FILES ->
                dataScope.copy(
                    fileRoots =
                        if (dataScope.fileAccessTier == FileAccessTier.SPECIFIC_FOLDERS) {
                            dataScope.fileRoots
                        } else {
                            emptySet()
                        },
                    allowMultiFileWrite = false,
                )
            MobileCapability.DEVICE_EXECUTION -> {
                val hasExecute = MobileOperationType.EXECUTE in validOps
                val cleanedApps =
                    dataScope.screenAllowedApps
                        .map(String::trim)
                        .filter { it.isNotBlank() && it !in phoneAssistHardSecurityPackages() }
                        .toSet()
                val controlAll = hasExecute && dataScope.screenReadAll && dataScope.screenControlAll
                dataScope.copy(
                    screenReadAll = dataScope.screenReadAll,
                    screenControlAll = controlAll,
                    screenAllowedApps =
                        if (dataScope.screenReadAll && (controlAll || !hasExecute)) {
                            emptySet()
                        } else {
                            cleanedApps
                        },
                    allowSelfAppControl = dataScope.allowSelfAppControl,
                    allowSystemUiControl = dataScope.allowSystemUiControl,
                    screenAllowTextInput = hasExecute && dataScope.screenAllowTextInput,
                )
            }
            MobileCapability.NOTIFICATIONS -> MobileDataScope()
        }
    if (capability == MobileCapability.DEVICE_EXECUTION &&
        !sanitizedScope.screenReadAll &&
        sanitizedScope.screenAllowedApps.isEmpty() &&
        !sanitizedScope.allowSelfAppControl &&
        !sanitizedScope.allowSystemUiControl
    ) {
        return null
    }
    val effectiveCustomDurationMs =
        if (duration == MobileGrantDuration.TIMED_CUSTOM) customDurationMs else null
    val expiresAt = effectiveCustomDurationMs?.let { nowWallMs + it }
    val effectiveOverrides =
        if (confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE) {
            operationConfirmationOverrides.filterKeys { it in validOps }
        } else {
            emptyMap()
        }
    return MobileCapabilityGrant(
        grantId = grantId,
        subject = subject,
        capability = capability,
        allowedOperations = validOps,
        dataScope = sanitizedScope,
        confirmationMode = confirmationMode,
        operationConfirmationOverrides = effectiveOverrides,
        duration = duration,
        allowBackground = effectiveBg,
        allowScreenLocked = effectiveLocked,
        createdAtWallMs = nowWallMs,
        expiresAtWallMs = expiresAt,
        customDurationMs = effectiveCustomDurationMs,
        boundTaskId = if (duration == MobileGrantDuration.DURING_TASK) boundTaskId else null,
        boundSessionId = if (duration == MobileGrantDuration.DURING_TASK) boundSessionId else null,
        localCalendarMutationsGranted =
            capability == MobileCapability.CALENDAR &&
                localCalendarHandlerEnabled &&
                validOps.any { it == MobileOperationType.UPDATE || it == MobileOperationType.DELETE },
    )
}

internal enum class MobileOperationType(
    val wireKey: String,
    val label: String,
) {
    READ("read", "读取"),
    CREATE("create", "创建"),
    UPDATE("update", "修改"),
    DELETE("delete", "删除"),
    SEND("send", "发送"),
    EXECUTE("execute", "执行"),
    ;

    val isMutating: Boolean
        get() = this != READ

    companion object {
        fun fromWireKey(key: String): MobileOperationType? = entries.firstOrNull { it.wireKey == key }
    }
}

internal enum class MobileConfirmationMode(
    val wireKey: String,
    val label: String,
) {
    ALWAYS_ASK("always_ask", "每次确认"),
    AUTO_IN_SCOPE("auto_in_scope", "范围内自动执行"),
    ;

    companion object {
        fun fromWireKey(key: String): MobileConfirmationMode? = entries.firstOrNull { it.wireKey == key }
    }
}

internal enum class MobileGrantDuration(
    val wireKey: String,
    val label: String,
) {
    DENY("deny", "拒绝"),
    ONCE("once", "仅本次"),
    DURING_TASK("during_task", "任务期间"),
    TIMED_CUSTOM("timed_custom", "自定义限时"),
    PERSISTENT_UNTIL_REVOKED("persistent_until_revoked", "持续至主动撤销"),
    ;

    companion object {
        fun fromWireKey(key: String): MobileGrantDuration? = entries.firstOrNull { it.wireKey == key }
    }
}

internal enum class CalendarDetailLevel(
    val wireKey: String,
    val label: String,
) {
    BUSY_ONLY("busy_only", "仅忙闲时间"),
    FULL_DETAILS("full_details", "完整日程详情"),
    ;

    fun permits(requested: CalendarDetailLevel): Boolean =
        when (this) {
            FULL_DETAILS -> true
            BUSY_ONLY -> requested == BUSY_ONLY
        }

    companion object {
        fun fromWireKey(key: String): CalendarDetailLevel? = entries.firstOrNull { it.wireKey == key }
    }
}

internal enum class LocationScopePrecision(
    val wireKey: String,
    val label: String,
) {
    NONE("none", "不共享"),
    APPROXIMATE("approximate", "城市 / 大约位置"),
    PRECISE("precise", "精确位置"),
    ;

    fun permits(requested: LocationScopePrecision): Boolean =
        when (this) {
            PRECISE -> requested != NONE
            APPROXIMATE -> requested == APPROXIMATE
            NONE -> false
        }

    fun toPhonePrecision(): PhoneLocationPrecision? =
        when (this) {
            NONE -> null
            APPROXIMATE -> PhoneLocationPrecision.APPROXIMATE
            PRECISE -> PhoneLocationPrecision.PRECISE
        }

    companion object {
        fun fromWireKey(key: String): LocationScopePrecision? = entries.firstOrNull { it.wireKey == key }

        fun fromPhonePrecision(precision: PhoneLocationPrecision?): LocationScopePrecision =
            when (precision) {
                PhoneLocationPrecision.PRECISE -> PRECISE
                PhoneLocationPrecision.APPROXIMATE -> APPROXIMATE
                null -> NONE
            }
    }
}

internal enum class FileAccessTier(
    val wireKey: String,
    val label: String,
) {
    DENIED("denied", "不允许访问"),
    SPECIFIC_FOLDERS("specific_folders", "指定文件夹"),
    ALL_FILES("all_files", "所有文件访问"),
    ;

    companion object {
        fun fromWireKey(key: String): FileAccessTier? = entries.firstOrNull { it.wireKey == key }
    }
}

internal sealed interface ScopeMatchResult {
    data object InScope : ScopeMatchResult

    data class OutOfScope(
        val reason: String,
    ) : ScopeMatchResult
}

internal data class MobileDataScope(
    val calendarIds: Set<String> = emptySet(),
    val allCalendars: Boolean = false,
    val calendarDetailLevel: CalendarDetailLevel = CalendarDetailLevel.BUSY_ONLY,
    val calendarMaxWindowDays: Int? = null,
    val calendarMaxIntervals: Int? = null,
    val calendarWritableFields: Set<String>? = null,
    val locationPrecision: LocationScopePrecision = LocationScopePrecision.NONE,
    val allReminders: Boolean = true,
    val reminderListIds: Set<String> = emptySet(),
    val allowRecurringReminders: Boolean = false,
    val allowSystemReminders: Boolean = false,
    val contactFields: Set<String> = emptySet(),
    val healthReadMetrics: Set<String> = emptySet(),
    val healthWriteMetrics: Set<String> = emptySet(),
    val fileAccessTier: FileAccessTier = FileAccessTier.DENIED,
    val fileRoots: Set<String> = emptySet(),
    val maxFileBytes: Long? = null,
    val allowMultiFileWrite: Boolean = false,
    val extraConstraints: Map<String, String> = emptyMap(),
    val screenReadAll: Boolean = false,
    val screenControlAll: Boolean = false,
    val screenAllowedApps: Set<String> = emptySet(),
    val allowSelfAppControl: Boolean = false,
    val allowSystemUiControl: Boolean = false,
    val screenAllowTextInput: Boolean = true,
) {
    init {
        require(calendarMaxWindowDays == null || calendarMaxWindowDays > 0) {
            "calendarMaxWindowDays must be positive when set"
        }
        require(calendarMaxIntervals == null || calendarMaxIntervals > 0) {
            "calendarMaxIntervals must be positive when set"
        }
        require(maxFileBytes == null || maxFileBytes > 0L) {
            "maxFileBytes must be positive when set"
        }
    }

    fun matches(request: MobileActionAccessRequest): ScopeMatchResult =
        when (request.capability) {
            MobileCapability.CALENDAR -> matchCalendar(request)
            MobileCapability.REMINDERS -> matchReminders(request)
            MobileCapability.LOCATION -> matchLocation(request)
            MobileCapability.CONTACTS -> matchContacts(request)
            MobileCapability.HEALTH -> matchHealth(request)
            MobileCapability.FILES -> matchFiles(request)
            MobileCapability.DEVICE_EXECUTION -> matchDeviceExecution(request)
            MobileCapability.NOTIFICATIONS -> matchConstraints(request)
        }

    private fun matchCalendar(request: MobileActionAccessRequest): ScopeMatchResult {
        if (!allCalendars) {
            if (calendarIds.isEmpty()) {
                return ScopeMatchResult.OutOfScope("未配置允许访问的日历范围")
            }
            if (request.operation.isMutating && request.requestedCalendarIds.isEmpty()) {
                val effectiveWritable =
                    request.writableCalendarIds?.let { calendarIds.intersect(it) } ?: calendarIds
                val singleCalendarCreate =
                    request.operation == MobileOperationType.CREATE && effectiveWritable.size == 1
                if (!singleCalendarCreate) {
                    return ScopeMatchResult.OutOfScope(
                        if (request.operation == MobileOperationType.CREATE) {
                            "已授权多个日历且未指定目标日历，无法确认写入目标"
                        } else {
                            "未明确目标日历，无法确认写入或删除在已授权日历范围内"
                        },
                    )
                }
            }
            if (request.requestedCalendarIds.isNotEmpty() && !request.requestedCalendarIds.all { it in calendarIds }) {
                return ScopeMatchResult.OutOfScope("目标日历超出已授权日历列表")
            }
        }
        val requestedDetail = request.requestedCalendarDetails
        if (request.operation == MobileOperationType.READ &&
            requestedDetail != null &&
            !calendarDetailLevel.permits(requestedDetail)
        ) {
            return ScopeMatchResult.OutOfScope("当前授权仅允许共享忙闲，不允许读取完整日程详情")
        }
        if (calendarMaxWindowDays != null &&
            request.requestedWindowDays != null &&
            request.requestedWindowDays > calendarMaxWindowDays.toDouble()
        ) {
            return ScopeMatchResult.OutOfScope("请求时间跨度超出自定义上限（$calendarMaxWindowDays 天）")
        }
        if (calendarWritableFields != null &&
            request.operation.isMutating &&
            request.requestedFields.isNotEmpty() &&
            !request.requestedFields.all { it in calendarWritableFields }
        ) {
            return ScopeMatchResult.OutOfScope("请求包含未授权修改的日程字段")
        }
        return matchConstraints(request)
    }

    private fun matchReminders(request: MobileActionAccessRequest): ScopeMatchResult {
        if (request.requestedRecurringReminder && !allowRecurringReminders) {
            return ScopeMatchResult.OutOfScope("当前授权未启用重复提醒规则")
        }
        if (request.requestedSystemReminder && !allowSystemReminders) {
            return ScopeMatchResult.OutOfScope("当前授权仅限本应用提醒，未开放系统提醒")
        }
        if (!allReminders) {
            if (reminderListIds.isEmpty()) {
                return ScopeMatchResult.OutOfScope("未配置允许访问的提醒清单范围")
            }
            if (request.operation.isMutating && request.requestedReminderListIds.isEmpty()) {
                return ScopeMatchResult.OutOfScope("未指定目标提醒清单，无法确认在已授权清单范围内")
            }
            if (request.requestedReminderListIds.isNotEmpty() &&
                !request.requestedReminderListIds.all { it in reminderListIds }
            ) {
                return ScopeMatchResult.OutOfScope("目标提醒清单不在已授权列表中")
            }
        }
        return matchConstraints(request)
    }

    private fun matchLocation(request: MobileActionAccessRequest): ScopeMatchResult {
        if (locationPrecision == LocationScopePrecision.NONE) {
            return ScopeMatchResult.OutOfScope("未配置允许共享的位置精度")
        }
        val requested = request.requestedLocationPrecision
        if (requested != null && !locationPrecision.permits(requested)) {
            return ScopeMatchResult.OutOfScope("请求的位置精度（${requested.label}）超出授权精度（${locationPrecision.label}）")
        }
        return matchConstraints(request)
    }

    private fun matchContacts(request: MobileActionAccessRequest): ScopeMatchResult {
        if (contactFields.isEmpty()) {
            return ScopeMatchResult.OutOfScope("未配置允许共享的联系人字段")
        }
        if (request.requestedContactFields.isNotEmpty() && !request.requestedContactFields.all { it in contactFields }) {
            return ScopeMatchResult.OutOfScope("请求的联系人字段超出授权范围")
        }
        return matchConstraints(request)
    }

    private fun matchHealth(request: MobileActionAccessRequest): ScopeMatchResult {
        val allowed =
            if (request.operation == MobileOperationType.READ) healthReadMetrics else healthWriteMetrics
        if (allowed.isEmpty()) {
            return ScopeMatchResult.OutOfScope("未配置允许访问的健康指标范围")
        }
        if (request.requestedHealthMetrics.isNotEmpty() && !request.requestedHealthMetrics.all { it in allowed }) {
            return ScopeMatchResult.OutOfScope("请求的健康指标超出授权范围")
        }
        return matchConstraints(request)
    }

    private fun matchFiles(request: MobileActionAccessRequest): ScopeMatchResult {
        when (fileAccessTier) {
            FileAccessTier.DENIED -> return ScopeMatchResult.OutOfScope("文件访问当前设为不允许")
            FileAccessTier.SPECIFIC_FOLDERS -> {
                val root = request.requestedFileRoot?.trim().orEmpty()
                if (fileRoots.isEmpty() || root.isEmpty() || root !in fileRoots) {
                    return ScopeMatchResult.OutOfScope("目标目录不在已授权的指定文件夹范围内")
                }
            }
            FileAccessTier.ALL_FILES -> {
                if (!request.allFilesOsPermissionGranted) {
                    return ScopeMatchResult.OutOfScope("系统未授予所有文件访问权限")
                }
            }
        }
        if (maxFileBytes != null && request.requestedFileBytes != null && request.requestedFileBytes > maxFileBytes) {
            return ScopeMatchResult.OutOfScope("文件大小超出自定义上限")
        }
        if (request.operation.isMutating && request.requestedFileCount > 1 && !allowMultiFileWrite) {
            return ScopeMatchResult.OutOfScope("当前授权未开启多文件批量修改")
        }
        return matchConstraints(request)
    }

    private fun matchDeviceExecution(request: MobileActionAccessRequest): ScopeMatchResult {
        val pkg = request.requestedPackageName?.trim().orEmpty()
        if (pkg.isNotEmpty() && pkg in phoneAssistHardSecurityPackages()) {
            return ScopeMatchResult.OutOfScope("系统权限与安装确认界面受安全保护，不允许自动操控")
        }
        if (request.requestedSelfApp && !allowSelfAppControl) {
            return ScopeMatchResult.OutOfScope("当前授权未开启操控本应用自身界面")
        }
        if (request.requestedSystemUi && !allowSystemUiControl) {
            return ScopeMatchResult.OutOfScope("当前授权未开启查看或操作桌面与系统设置")
        }
        if (request.requestedTextInput && !screenAllowTextInput) {
            return ScopeMatchResult.OutOfScope("当前授权未开启自动输入文字")
        }
        val hasAnyScope =
            screenReadAll || screenAllowedApps.isNotEmpty() || allowSelfAppControl || allowSystemUiControl
        if (!hasAnyScope) {
            return ScopeMatchResult.OutOfScope("未配置允许查看或操控的应用范围")
        }
        if (!request.requestedSelfApp && !request.requestedSystemUi) {
            if (pkg.isNotEmpty() && !screenReadAll && pkg !in screenAllowedApps) {
                return ScopeMatchResult.OutOfScope("目标应用不在已授权的应用范围内")
            }
            if (request.operation == MobileOperationType.EXECUTE) {
                val canControlTarget =
                    when {
                        screenReadAll && screenControlAll -> true
                        pkg.isNotEmpty() -> pkg in screenAllowedApps
                        else -> screenControlAll || screenAllowedApps.isNotEmpty()
                    }
                if (!canControlTarget) {
                    return ScopeMatchResult.OutOfScope("当前授权仅允许查看该应用，不允许自动操作")
                }
            }
        }
        return matchConstraints(request)
    }

    private fun matchConstraints(request: MobileActionAccessRequest): ScopeMatchResult {
        for ((key, expected) in extraConstraints) {
            val actual = request.extraAttributes[key]
            if (actual != expected) {
                return ScopeMatchResult.OutOfScope("请求不满足附加范围限制（$key）")
            }
        }
        return ScopeMatchResult.InScope
    }

    fun toJson(): JSONObject =
        JSONObject().apply {
            put("calendar_ids", JSONArray(calendarIds.sorted()))
            put("all_calendars", allCalendars)
            put("calendar_detail_level", calendarDetailLevel.wireKey)
            if (calendarMaxWindowDays != null) put("calendar_max_window_days", calendarMaxWindowDays)
            if (calendarMaxIntervals != null) put("calendar_max_intervals", calendarMaxIntervals)
            if (calendarWritableFields != null) {
                put("calendar_writable_fields", JSONArray(calendarWritableFields.sorted()))
            }
            put("location_precision", locationPrecision.wireKey)
            put("all_reminders", allReminders)
            put("reminder_list_ids", JSONArray(reminderListIds.sorted()))
            put("allow_recurring_reminders", allowRecurringReminders)
            put("allow_system_reminders", allowSystemReminders)
            put("contact_fields", JSONArray(contactFields.sorted()))
            put("health_read_metrics", JSONArray(healthReadMetrics.sorted()))
            put("health_write_metrics", JSONArray(healthWriteMetrics.sorted()))
            put("file_access_tier", fileAccessTier.wireKey)
            put("file_roots", JSONArray(fileRoots.sorted()))
            if (maxFileBytes != null) put("max_file_bytes", maxFileBytes)
            put("allow_multi_file_write", allowMultiFileWrite)
            if (extraConstraints.isNotEmpty()) {
                val obj = JSONObject()
                extraConstraints.toSortedMap().forEach { (k, v) -> obj.put(k, v) }
                put("extra_constraints", obj)
            }
            put("screen_read_all", screenReadAll)
            put("screen_control_all", screenControlAll)
            put("screen_allowed_apps", JSONArray(screenAllowedApps.sorted()))
            put("allow_self_app_control", allowSelfAppControl)
            put("allow_system_ui_control", allowSystemUiControl)
            put("screen_allow_text_input", screenAllowTextInput)
        }

    companion object {
        fun fromJson(json: JSONObject?): MobileDataScope {
            if (json == null) return MobileDataScope()
            val extra = linkedMapOf<String, String>()
            json.optJSONObject("extra_constraints")?.let { obj ->
                obj.keys().forEach { key ->
                    val value = obj.opt(key) as? String
                    if (value != null) extra[key] = value
                }
            }
            return MobileDataScope(
                calendarIds = json.optStringSet("calendar_ids"),
                allCalendars = json.optBoolean("all_calendars", false),
                calendarDetailLevel =
                    CalendarDetailLevel.fromWireKey(json.optString("calendar_detail_level"))
                        ?: CalendarDetailLevel.BUSY_ONLY,
                calendarMaxWindowDays = json.optPositiveInt("calendar_max_window_days"),
                calendarMaxIntervals = json.optPositiveInt("calendar_max_intervals"),
                calendarWritableFields =
                    if (json.has("calendar_writable_fields") && !json.isNull("calendar_writable_fields")) {
                        json.optStringSet("calendar_writable_fields")
                    } else {
                        null
                    },
                locationPrecision =
                    LocationScopePrecision.fromWireKey(json.optString("location_precision"))
                        ?: LocationScopePrecision.NONE,
                allReminders = json.optBoolean("all_reminders", true),
                reminderListIds = json.optStringSet("reminder_list_ids"),
                allowRecurringReminders = json.optBoolean("allow_recurring_reminders", false),
                allowSystemReminders = json.optBoolean("allow_system_reminders", false),
                contactFields = json.optStringSet("contact_fields"),
                healthReadMetrics = json.optStringSet("health_read_metrics"),
                healthWriteMetrics = json.optStringSet("health_write_metrics"),
                fileAccessTier =
                    FileAccessTier.fromWireKey(json.optString("file_access_tier"))
                        ?: FileAccessTier.DENIED,
                fileRoots = json.optStringSet("file_roots"),
                maxFileBytes = json.optPositiveLong("max_file_bytes"),
                allowMultiFileWrite = json.optBoolean("allow_multi_file_write", false),
                extraConstraints = extra,
                screenReadAll = json.optBoolean("screen_read_all", false),
                screenControlAll = json.optBoolean("screen_control_all", false),
                screenAllowedApps = json.optStringSet("screen_allowed_apps"),
                allowSelfAppControl = json.optBoolean("allow_self_app_control", false),
                allowSystemUiControl = json.optBoolean("allow_system_ui_control", false),
                screenAllowTextInput = json.optBoolean("screen_allow_text_input", true),
            )
        }
    }
}

internal data class MobileCapabilityGrant(
    val grantId: String = UUID.randomUUID().toString(),
    val subject: MobileGrantSubject,
    val capability: MobileCapability,
    val allowedOperations: Set<MobileOperationType>,
    val dataScope: MobileDataScope,
    val confirmationMode: MobileConfirmationMode,
    val operationConfirmationOverrides: Map<MobileOperationType, MobileConfirmationMode> = emptyMap(),
    val duration: MobileGrantDuration,
    val allowBackground: Boolean = false,
    val allowScreenLocked: Boolean = false,
    val createdAtWallMs: Long,
    val expiresAtWallMs: Long? = null,
    val customDurationMs: Long? = null,
    val boundTaskId: String? = null,
    val boundSessionId: String? = null,
    val revokedAtWallMs: Long? = null,
    val consumedAtWallMs: Long? = null,
    val revocationGeneration: Long = 0L,
    val localCalendarMutationsGranted: Boolean = false,
) {
    init {
        require(grantId.isNotBlank()) { "grantId must not be blank" }
        if (duration == MobileGrantDuration.TIMED_CUSTOM) {
            require(expiresAtWallMs != null && expiresAtWallMs > createdAtWallMs) {
                "TIMED_CUSTOM grant requires expiresAtWallMs > createdAtWallMs"
            }
        }
        if (duration == MobileGrantDuration.DURING_TASK) {
            require(!boundTaskId.isNullOrBlank()) {
                "DURING_TASK grant requires boundTaskId"
            }
        }
    }

    val isRevoked: Boolean
        get() = revokedAtWallMs != null

    val isConsumed: Boolean
        get() = duration == MobileGrantDuration.ONCE && consumedAtWallMs != null

    fun isExpired(nowWallMs: Long): Boolean =
        duration == MobileGrantDuration.TIMED_CUSTOM &&
            (expiresAtWallMs == null || nowWallMs >= expiresAtWallMs)

    fun effectiveSupportedOperations(localCalendarHandlerEnabled: Boolean = false): Set<MobileOperationType> {
        val base = supportedOperationsFor(capability, localCalendarHandlerEnabled).toSet()
        val allowed =
            if (capability == MobileCapability.CALENDAR && !localCalendarMutationsGranted) {
                base - setOf(MobileOperationType.UPDATE, MobileOperationType.DELETE)
            } else {
                base
            }
        return allowedOperations.intersect(allowed)
    }

    fun hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled: Boolean = false): Boolean =
        duration != MobileGrantDuration.DENY &&
            allowedOperations.isNotEmpty() &&
            effectiveSupportedOperations(localCalendarHandlerEnabled).isEmpty()

    /** True if this policy entry is currently in force (including active explicit DENY rules). */
    fun isActiveAt(nowWallMs: Long): Boolean = !isRevoked && !isConsumed && !isExpired(nowWallMs)

    /** True ONLY if this entry actively permits execution (explicitly excludes DENY and legacy-only rules). */
    fun isPermittingAt(
        nowWallMs: Long,
        localCalendarHandlerEnabled: Boolean = false,
    ): Boolean =
        duration != MobileGrantDuration.DENY &&
            isActiveAt(nowWallMs) &&
            effectiveSupportedOperations(localCalendarHandlerEnabled).isNotEmpty()

    internal fun coversRequestAt(
        request: MobileActionAccessRequest,
        nowWallMs: Long,
        localCalendarHandlerEnabled: Boolean = false,
    ): Boolean =
        isPermittingAt(nowWallMs, localCalendarHandlerEnabled) &&
            request.operation in effectiveSupportedOperations(localCalendarHandlerEnabled) &&
            dataScope.matches(request) is ScopeMatchResult.InScope &&
            coversOmittedCalendarCreate(request) &&
            matchesTask(request.taskId, request.sessionId) &&
            (request.inForeground || allowBackground) &&
            (request.screenUnlocked || allowScreenLocked)

    private fun coversOmittedCalendarCreate(request: MobileActionAccessRequest): Boolean {
        if (request.capability != MobileCapability.CALENDAR ||
            request.operation != MobileOperationType.CREATE ||
            request.requestedCalendarIds.isNotEmpty()
        ) {
            return true
        }
        val targets = effectiveCalendarCreateTargets(this, request.writableCalendarIds)
        return targets != null && targets.size == 1
    }

    fun effectiveConfirmationMode(operation: MobileOperationType): MobileConfirmationMode =
        operationConfirmationOverrides[operation] ?: confirmationMode

    fun hasAnyAlwaysAskOperation(localCalendarHandlerEnabled: Boolean = false): Boolean =
        confirmationMode == MobileConfirmationMode.ALWAYS_ASK ||
            effectiveSupportedOperations(localCalendarHandlerEnabled).any {
                effectiveConfirmationMode(it) == MobileConfirmationMode.ALWAYS_ASK
            }

    fun matchesTask(
        taskId: String?,
        sessionId: String?,
    ): Boolean {
        if (duration != MobileGrantDuration.DURING_TASK) return true
        if (boundTaskId == null) return false
        if (boundTaskId.startsWith(SESSION_BOUND_TASK_PREFIX) && boundSessionId != null) {
            return sessionId == boundSessionId
        }
        if (taskId != boundTaskId) return false
        return boundSessionId == null || sessionId == boundSessionId
    }

    fun toJson(): JSONObject =
        JSONObject().apply {
            put("grant_id", grantId)
            put("subject", subject.toJson())
            put("capability", capability.wireKey)
            put("allowed_operations", JSONArray(allowedOperations.map { it.wireKey }.sorted()))
            put("data_scope", dataScope.toJson())
            put("confirmation_mode", confirmationMode.wireKey)
            if (operationConfirmationOverrides.isNotEmpty()) {
                val overrides = JSONObject()
                operationConfirmationOverrides.entries
                    .sortedBy { it.key.wireKey }
                    .forEach { (op, mode) -> overrides.put(op.wireKey, mode.wireKey) }
                put("operation_confirmation_overrides", overrides)
            }
            put("duration", duration.wireKey)
            put("allow_background", allowBackground)
            put("allow_screen_locked", allowScreenLocked)
            put("created_at_wall_ms", createdAtWallMs)
            if (expiresAtWallMs != null) put("expires_at_wall_ms", expiresAtWallMs)
            if (customDurationMs != null) put("custom_duration_ms", customDurationMs)
            if (boundTaskId != null) put("bound_task_id", boundTaskId)
            if (boundSessionId != null) put("bound_session_id", boundSessionId)
            if (revokedAtWallMs != null) put("revoked_at_wall_ms", revokedAtWallMs)
            if (consumedAtWallMs != null) put("consumed_at_wall_ms", consumedAtWallMs)
            put("revocation_generation", revocationGeneration)
            if (localCalendarMutationsGranted) put("local_calendar_mutations_granted", true)
        }

    companion object {
        fun fromJson(json: JSONObject): MobileCapabilityGrant? =
            runCatching {
                val subject = MobileGrantSubject.fromJson(json.getJSONObject("subject")) ?: return null
                val capability = MobileCapability.fromWireKey(json.getString("capability")) ?: return null
                val duration = MobileGrantDuration.fromWireKey(json.getString("duration")) ?: return null
                val confirmationMode =
                    MobileConfirmationMode.fromWireKey(json.getString("confirmation_mode"))
                        ?: MobileConfirmationMode.ALWAYS_ASK
                val ops =
                    json
                        .optStringSet("allowed_operations")
                        .mapNotNull(MobileOperationType::fromWireKey)
                        .toSet()
                val overrides = linkedMapOf<MobileOperationType, MobileConfirmationMode>()
                json.optJSONObject("operation_confirmation_overrides")?.let { obj ->
                    obj.keys().forEach { key ->
                        val op = MobileOperationType.fromWireKey(key)
                        val mode = MobileConfirmationMode.fromWireKey(obj.optString(key))
                        if (op != null && mode != null) overrides[op] = mode
                    }
                }
                val parsedAllowBackground = json.optBoolean("allow_background", false)
                MobileCapabilityGrant(
                    grantId = json.getString("grant_id"),
                    subject = subject,
                    capability = capability,
                    allowedOperations = ops,
                    dataScope = MobileDataScope.fromJson(json.optJSONObject("data_scope")),
                    confirmationMode = confirmationMode,
                    operationConfirmationOverrides = overrides,
                    duration = duration,
                    allowBackground = parsedAllowBackground,
                    allowScreenLocked = parsedAllowBackground && json.optBoolean("allow_screen_locked", false),
                    createdAtWallMs = json.getLong("created_at_wall_ms"),
                    expiresAtWallMs = json.optLongOrNull("expires_at_wall_ms"),
                    customDurationMs = json.optLongOrNull("custom_duration_ms"),
                    boundTaskId = json.optNonBlankString("bound_task_id"),
                    boundSessionId = json.optNonBlankString("bound_session_id"),
                    revokedAtWallMs = json.optLongOrNull("revoked_at_wall_ms"),
                    consumedAtWallMs = json.optLongOrNull("consumed_at_wall_ms"),
                    revocationGeneration = json.optLong("revocation_generation", 0L),
                    localCalendarMutationsGranted = json.optBoolean("local_calendar_mutations_granted", false),
                )
            }.getOrNull()
    }
}

internal data class MobileActionAccessRequest(
    val subject: MobileGrantSubject,
    val capability: MobileCapability,
    val operation: MobileOperationType,
    val actionName: String,
    val requestId: String,
    val nowWallMs: Long,
    val taskId: String? = null,
    val sessionId: String? = null,
    val requestedCalendarIds: Set<String> = emptySet(),
    val writableCalendarIds: Set<String>? = null,
    val requestedCalendarDetails: CalendarDetailLevel? = null,
    val requestedWindowDays: Double? = null,
    val requestedFields: Set<String> = emptySet(),
    val requestedLocationPrecision: LocationScopePrecision? = null,
    val requestedRecurringReminder: Boolean = false,
    val requestedSystemReminder: Boolean = false,
    val requestedReminderListIds: Set<String> = emptySet(),
    val requestedContactFields: Set<String> = emptySet(),
    val requestedHealthMetrics: Set<String> = emptySet(),
    val requestedFileRoot: String? = null,
    val requestedFileBytes: Long? = null,
    val requestedFileCount: Int = 1,
    val extraAttributes: Map<String, String> = emptyMap(),
    val inForeground: Boolean = true,
    val screenUnlocked: Boolean = true,
    val osPermissionGranted: Boolean = true,
    val osMandatesInteractiveConsent: Boolean = false,
    val substantiveAmbiguity: String? = null,
    val requestedPackageName: String? = null,
    val requestedSelfApp: Boolean = false,
    val requestedSystemUi: Boolean = false,
    val requestedTextInput: Boolean = false,
    val allFilesOsPermissionGranted: Boolean = false,
)

internal enum class ConfirmationReason {
    NO_GRANT,
    OPERATION_NOT_GRANTED,
    OUT_OF_SCOPE,
    USER_ALWAYS_ASK,
    OS_MANDATED,
    SUBSTANTIVE_AMBIGUITY,
    BACKGROUND_NOT_ALLOWED,
    SCREEN_LOCKED_NOT_ALLOWED,
}

internal enum class DenialReason {
    EXPLICITLY_DENIED,
    REVOKED,
    EXPIRED,
    CONSUMED,
    OS_PERMISSION_MISSING,
    SUBJECT_MISMATCH,
}

internal sealed interface MobileGrantDecision {
    data class AllowAutonomous(
        val grant: MobileCapabilityGrant,
        val generation: Long,
        val subjectGeneration: Long = 0L,
    ) : MobileGrantDecision

    data class RequireConfirmation(
        val reason: ConfirmationReason,
        val grant: MobileCapabilityGrant?,
        val detail: String,
        val review: MobileActionReview? = null,
    ) : MobileGrantDecision

    data class Deny(
        val reason: DenialReason,
        val detail: String,
    ) : MobileGrantDecision
}

internal fun effectiveCalendarCreateTargets(
    grant: MobileCapabilityGrant,
    writableCalendarIds: Set<String>?,
): Set<String>? =
    if (grant.dataScope.allCalendars) {
        writableCalendarIds
    } else {
        writableCalendarIds?.let { grant.dataScope.calendarIds.intersect(it) } ?: grant.dataScope.calendarIds
    }

internal class MobileGrantPolicyEngine(
    private val store: MobileGrantStore,
    private val coordinator: MobileExecutionCoordinator? = null,
) {
    fun evaluate(
        request: MobileActionAccessRequest,
        localCalendarHandlerEnabled: Boolean = false,
    ): MobileGrantDecision {
        val revoked =
            store.isRetired(request.subject) ||
                coordinator?.isRequestRevoked(request.subject, request.requestId, request.nowWallMs) == true ||
                store.isRequestRevoked(request.subject, request.requestId, request.nowWallMs)
        if (revoked) {
            return MobileGrantDecision.Deny(
                DenialReason.REVOKED,
                "此请求所属授权已撤销，不会自动重放或续做。",
            )
        }
        if (!request.osPermissionGranted) {
            return MobileGrantDecision.Deny(
                DenialReason.OS_PERMISSION_MISSING,
                "缺少 Android 系统权限，请先在系统授权页授予后再操作。",
            )
        }
        if (request.operation !in supportedOperationsFor(request.capability, localCalendarHandlerEnabled)) {
            return MobileGrantDecision.Deny(
                DenialReason.EXPLICITLY_DENIED,
                "当前版本不支持「${request.capability.label} · ${request.operation.label}」操作",
            )
        }
        val activeForCapability =
            store
                .activeGrantsFor(request.subject, request.nowWallMs)
                .filter { it.capability == request.capability }
                .filter { it.subject.matches(request.subject) }

        val explicitDeny =
            activeForCapability.firstOrNull { grant ->
                grant.duration == MobileGrantDuration.DENY &&
                    (grant.allowedOperations.isEmpty() || request.operation in grant.allowedOperations)
            }
        if (explicitDeny != null) {
            return MobileGrantDecision.Deny(
                DenialReason.EXPLICITLY_DENIED,
                "用户已拒绝「${request.capability.label}」的${request.operation.label}权限。",
            )
        }

        val matchingTaskGrants =
            activeForCapability.filter { grant ->
                grant.duration != MobileGrantDuration.DENY &&
                    grant.matchesTask(request.taskId, request.sessionId)
            }
        if (matchingTaskGrants.isEmpty()) {
            return MobileGrantDecision.RequireConfirmation(
                ConfirmationReason.NO_GRANT,
                null,
                "尚未授予此 Bot「${request.capability.label}」权限，请确认本次操作或设置授权范围。",
            )
        }

        val operationGrants =
            matchingTaskGrants.filter { request.operation in it.effectiveSupportedOperations(localCalendarHandlerEnabled) }
        if (operationGrants.isEmpty()) {
            return MobileGrantDecision.RequireConfirmation(
                ConfirmationReason.OPERATION_NOT_GRANTED,
                matchingTaskGrants.first(),
                "当前授权未包含「${request.operation.label}」操作，需要你明确确认。",
            )
        }

        val omittedCalendarAmbiguity = resolveOmittedCalendarCreateAmbiguity(request, operationGrants)
        val generation = store.capabilityGenerationFor(request.subject, request.capability)
        var bestFallback: MobileGrantDecision.RequireConfirmation? = null
        var bestFallbackPriority = Int.MAX_VALUE

        for (grant in operationGrants) {
            when (val scopeCheck = grant.dataScope.matches(request)) {
                is ScopeMatchResult.OutOfScope -> {
                    val candidate =
                        MobileGrantDecision.RequireConfirmation(
                            ConfirmationReason.OUT_OF_SCOPE,
                            grant,
                            scopeCheck.reason,
                        )
                    if (6 < bestFallbackPriority) {
                        bestFallback = candidate
                        bestFallbackPriority = 6
                    }
                    continue
                }
                ScopeMatchResult.InScope -> Unit
            }
            if (!request.inForeground && !grant.allowBackground) {
                val candidate =
                    MobileGrantDecision.RequireConfirmation(
                        ConfirmationReason.BACKGROUND_NOT_ALLOWED,
                        grant,
                        "当前授权未开启后台执行，需返回前台或开启后台授权。",
                    )
                if (5 < bestFallbackPriority) {
                    bestFallback = candidate
                    bestFallbackPriority = 5
                }
                continue
            }
            if (!request.screenUnlocked && !(grant.allowBackground && grant.allowScreenLocked)) {
                val candidate =
                    MobileGrantDecision.RequireConfirmation(
                        ConfirmationReason.SCREEN_LOCKED_NOT_ALLOWED,
                        grant,
                        "当前授权未开启后台与锁屏执行，需解锁设备或先开启后台及锁屏执行。",
                    )
                if (4 < bestFallbackPriority) {
                    bestFallback = candidate
                    bestFallbackPriority = 4
                }
                continue
            }
            if (request.osMandatesInteractiveConsent) {
                val candidate =
                    MobileGrantDecision.RequireConfirmation(
                        ConfirmationReason.OS_MANDATED,
                        grant,
                        "Android 系统要求由你亲自确认此操作。",
                    )
                if (2 < bestFallbackPriority) {
                    bestFallback = candidate
                    bestFallbackPriority = 2
                }
                continue
            }
            if (!request.substantiveAmbiguity.isNullOrBlank()) {
                val candidate =
                    MobileGrantDecision.RequireConfirmation(
                        ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                        grant,
                        request.substantiveAmbiguity,
                    )
                if (1 < bestFallbackPriority) {
                    bestFallback = candidate
                    bestFallbackPriority = 1
                }
                continue
            }
            if (grant.effectiveConfirmationMode(request.operation) == MobileConfirmationMode.ALWAYS_ASK) {
                val candidate =
                    MobileGrantDecision.RequireConfirmation(
                        ConfirmationReason.USER_ALWAYS_ASK,
                        grant,
                        "已按你的设置为「${request.capability.label} · ${request.operation.label}」启用每次确认。",
                    )
                if (3 < bestFallbackPriority) {
                    bestFallback = candidate
                    bestFallbackPriority = 3
                }
                continue
            }
            if (omittedCalendarAmbiguity != null) {
                return omittedCalendarAmbiguity
            }
            return MobileGrantDecision.AllowAutonomous(grant, generation, store.subjectGenerationFor(request.subject))
        }

        return bestFallback ?: MobileGrantDecision.RequireConfirmation(
            ConfirmationReason.NO_GRANT,
            null,
            "未匹配到可执行授权，请确认。",
        )
    }

    private fun resolveOmittedCalendarCreateAmbiguity(
        request: MobileActionAccessRequest,
        operationGrants: List<MobileCapabilityGrant>,
    ): MobileGrantDecision.RequireConfirmation? {
        if (request.capability != MobileCapability.CALENDAR ||
            request.operation != MobileOperationType.CREATE ||
            request.requestedCalendarIds.isNotEmpty()
        ) {
            return null
        }
        if (operationGrants.size <= 1) {
            val single = operationGrants.singleOrNull() ?: return null
            if (!single.dataScope.allCalendars) return null
            val targets = effectiveCalendarCreateTargets(single, request.writableCalendarIds)
            if (targets == null || targets.size > 1) {
                return MobileGrantDecision.RequireConfirmation(
                    ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                    single,
                    "当前授权覆盖多个或全部可写日历且未指定目标日历，无法确认写入目标，请指定 calendar_id 或确认。",
                )
            }
            return null
        }
        val union = linkedSetOf<String>()
        var hasUnbounded = false
        for (candidate in operationGrants) {
            val targets = effectiveCalendarCreateTargets(candidate, request.writableCalendarIds)
            if (targets == null) {
                hasUnbounded = true
            } else {
                union.addAll(targets)
            }
        }
        if (hasUnbounded || union.size > 1) {
            return MobileGrantDecision.RequireConfirmation(
                ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                operationGrants.first(),
                "当前同时存在多个授权可写日历且未指定目标日历，无法确认写入目标，请指定 calendar_id 或确认。",
            )
        }
        if (union.size == 1) {
            val targetId = union.single()
            val matchingTargetGrants =
                operationGrants.filter { candidate ->
                    candidate.dataScope.allCalendars || targetId in candidate.dataScope.calendarIds
                }
            val alwaysAskGrant =
                matchingTargetGrants.firstOrNull {
                    it.effectiveConfirmationMode(request.operation) == MobileConfirmationMode.ALWAYS_ASK
                }
            val hasAutoInScope =
                matchingTargetGrants.any {
                    it.effectiveConfirmationMode(request.operation) == MobileConfirmationMode.AUTO_IN_SCOPE
                }
            if (alwaysAskGrant != null && hasAutoInScope) {
                return MobileGrantDecision.RequireConfirmation(
                    ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                    alwaysAskGrant,
                    "目标日历同时存在自动执行与每次确认的授权规则，需由你确认本次写入。",
                )
            }
        }
        return null
    }
}

internal enum class MobileExecutionStatus(
    val wireKey: String,
    val label: String,
    val terminal: Boolean,
) {
    QUEUED("queued", "排队中", false),
    AWAITING_CONFIRMATION("awaiting_confirmation", "等待确认", false),
    RUNNING("running", "执行中", false),
    SUCCEEDED("succeeded", "已完成", true),
    FAILED("failed", "失败", true),
    DENIED("denied", "已拒绝", true),
    CANCELLED_BY_REVOCATION("cancelled_by_revocation", "撤权已停", true),
    CANCELLED_BY_USER("cancelled_by_user", "已停止", true),
    TIMED_OUT("timed_out", "已超时", true),
}

internal data class MobileExecutionLedgerEntry(
    val entryId: String,
    val requestId: String,
    val subject: MobileGrantSubject,
    val capability: MobileCapability,
    val operation: MobileOperationType,
    val actionName: String,
    val scopeSummary: String,
    val grantId: String?,
    val autonomous: Boolean,
    val status: MobileExecutionStatus,
    val startedAtWallMs: Long,
    val finishedAtWallMs: Long? = null,
    val summary: String = "",
    val error: String? = null,
)

internal fun isCapabilityExplicitlyDenied(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    capability: MobileCapability,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean =
    store != null &&
        subject != null &&
        store.activeGrantsFor(subject, nowWallMs).any {
            it.capability == capability && it.duration == MobileGrantDuration.DENY && !it.isRevoked
        }

internal class MobileExecutionHandle internal constructor(
    val entryId: String,
    val requestId: String,
    val subject: MobileGrantSubject,
    val capability: MobileCapability,
    val operation: MobileOperationType,
    val grantId: String?,
    val grantDuration: MobileGrantDuration?,
    val autonomous: Boolean,
    val taskId: String?,
    val originalRequest: MobileActionAccessRequest,
    val capturedSubjectGeneration: Long,
    val capturedCapabilityGeneration: Long,
    val capturedSessionCapGeneration: Long = 0L,
    val requestExpiresAtWallMs: Long? = null,
    val requestLease: String? = null,
    internal val onCancel: () -> Unit,
) {
    internal val cancelled = AtomicBoolean(false)
    internal val consumedBySelf = AtomicBoolean(false)

    @Volatile internal var resolvedHealthMetrics: Set<String>? = null

    @Volatile internal var usedHealthHistory: Boolean = false

    val isCancelled: Boolean
        get() = cancelled.get()
}

/** In-memory evidence only. A later grant for the same capability cannot authorize an older claim. */
internal class MobileClaimGrants(
    private val subjectGeneration: Long,
    private val generations: Map<MobileCapability, Long>,
    private val active: Map<MobileCapability, List<String>>,
    private val readable: Boolean,
) {
    fun forCapability(capability: MobileCapability) =
        MobileClaimGrant(
            capability,
            subjectGeneration,
            generations[capability] ?: 0L,
            active[capability].orEmpty().toSet(),
            readable,
        )
}

internal class MobileClaimGrant(
    val capability: MobileCapability,
    private val subjectGeneration: Long,
    private val generation: Long,
    private val activeIds: Set<String>,
    private val readable: Boolean,
) {
    fun matches(current: MobileClaimGrant): Boolean =
        readable &&
            current.readable &&
            capability == current.capability &&
            subjectGeneration == current.subjectGeneration &&
            generation == current.generation &&
            activeIds == current.activeIds
}

internal class MobileLeaseClaim(
    val lease: String,
    val grant: MobileClaimGrant? = null,
)

/**
 * Coordinates live and queued executions with per-capability + subject-wide revocation fencing,
 * persisted revoked-request tombstones, and a live execution ledger.
 * Revocation or policy narrowing cancels matching in-flight & queued actions immediately;
 * re-granting NEVER replays them (even across process restarts).
 */
internal class MobileGrantRuntime private constructor() {
    val listeners = java.util.concurrent.CopyOnWriteArrayList<(MobileGrantSubject?) -> Unit>()
    val blocked = mutableSetOf<String>()
    val active = ConcurrentHashMap<String, MobileExecutionHandle>()
    val pendingDeliveries = ConcurrentHashMap<String, MobileExecutionHandle>()
    val revokedRequests = ConcurrentHashMap<String, Long>()
    val latestRequestLeases = ConcurrentHashMap<String, MobileLeaseClaim>()
    val fenceListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    val stopEpochs = ConcurrentHashMap<String, AtomicLong>()
    val lastSubjectGenerations = ConcurrentHashMap<String, Long>()
    val sessionCaps = ConcurrentHashMap<String, MobileSessionScopeCap>()
    val nextCapGeneration = AtomicLong(1L)
    val ledgerLock = Any()
    val ledgerEntries = ArrayDeque<MobileExecutionLedgerEntry>()
    val ledger = MutableStateFlow<List<MobileExecutionLedgerEntry>>(emptyList())

    companion object {
        // Android wrappers all point to the same application-private preferences. Tests can use
        // multiple facades on one backend, or independent stores without cross-test interference.
        private val android = MobileGrantRuntime()
        private val isolated = java.util.WeakHashMap<MobileGrantStorage, MobileGrantRuntime>()

        @Synchronized
        fun forStorage(storage: MobileGrantStorage): MobileGrantRuntime =
            if (storage is SharedPreferencesMobileGrantStorage) {
                android
            } else {
                isolated.getOrPut(storage) { MobileGrantRuntime() }
            }
    }
}

internal class MobileExecutionCoordinator(
    private val store: MobileGrantStore,
    private val clockWallMs: () -> Long = System::currentTimeMillis,
) {
    private val active = store.runtime.active
    private val pendingDeliveries = store.runtime.pendingDeliveries
    private val revokedRequests = store.runtime.revokedRequests
    private val latestRequestLeases = store.runtime.latestRequestLeases
    private val ledgerLock = store.runtime.ledgerLock
    private val ledgerEntries = store.runtime.ledgerEntries
    private val _ledgerFlow = store.runtime.ledger
    val ledgerFlow: StateFlow<List<MobileExecutionLedgerEntry>> = _ledgerFlow.asStateFlow()

    private fun requestFenceKey(
        subject: MobileGrantSubject,
        requestId: String,
    ): String = "${subject.storageKey()}\u0000$requestId"

    /** Unlike a new claim, a queued handoff needs positive evidence of this exact lease. */
    fun holdsClaimedLease(
        subject: MobileGrantSubject,
        requestId: String,
        lease: String,
    ): Boolean = lease.isNotBlank() && latestRequestLeases[requestFenceKey(subject, requestId)]?.lease == lease

    fun observeRequestFence(
        subject: MobileGrantSubject,
        requestId: String,
        onChanged: () -> Unit,
    ): AutoCloseable {
        val key = requestFenceKey(subject, requestId)
        val listener: (String) -> Unit = { if (it == key) onChanged() }
        store.runtime.fenceListeners.add(listener)
        return AutoCloseable { store.runtime.fenceListeners.remove(listener) }
    }

    private fun requestFenceChanged(key: String) {
        store.runtime.fenceListeners.forEach { listener -> runCatching { listener(key) }.getOrNull() }
    }

    private fun markRevoked(
        subject: MobileGrantSubject,
        requestId: String,
        nowWallMs: Long,
    ) {
        val key = requestFenceKey(subject, requestId)
        revokedRequests[key] = nowWallMs
        requestFenceChanged(key)
    }

    /** Check before reservation or execution, never after consuming a one-use grant. */
    fun claimGrantCurrent(
        subject: MobileGrantSubject,
        requestId: String,
        lease: String,
        nowWallMs: Long,
    ): Boolean {
        val captured = latestRequestLeases[requestFenceKey(subject, requestId)] ?: return true
        if (captured.lease != lease) return false
        val original = captured.grant ?: return true
        return original.matches(store.claimGrants(subject, nowWallMs).forCapability(original.capability))
    }

    fun acceptClaim(
        subject: MobileGrantSubject,
        requestId: String,
        lease: String,
        nowWallMs: Long,
    ): Boolean {
        if (claimGrantCurrent(subject, requestId, lease, nowWallMs)) return true
        if (holdsClaimedLease(subject, requestId, lease)) recordRevokedFence(subject, listOf(requestId), nowWallMs)
        return false
    }

    /** Records the latest server-issued lease for [requestId] and cancels any in-flight handle with an older lease. */
    fun registerClaimedLease(
        subject: MobileGrantSubject,
        requestId: String,
        lease: String,
        nowWallMs: Long = clockWallMs(),
        claimGrant: MobileClaimGrant? = null,
    ) {
        if (lease.isBlank()) return
        val key = requestFenceKey(subject, requestId)
        val next = MobileLeaseClaim(lease, claimGrant)
        val retained =
            latestRequestLeases.compute(key) { _, previous ->
                if (previous?.lease == lease && previous.grant != null) previous else next
            }
        if (retained === next) requestFenceChanged(key)
        if (latestRequestLeases.size > MAX_REVOKED_REQUEST_TOMBSTONES * 4) {
            val activeKeys =
                buildSet {
                    active.values.forEach { add(requestFenceKey(it.subject, it.requestId)) }
                    pendingDeliveries.values.forEach { add(requestFenceKey(it.subject, it.requestId)) }
                }
            for ((oldKey, oldLease) in latestRequestLeases) {
                if (oldKey !in activeKeys && oldKey != key && latestRequestLeases.remove(oldKey, oldLease)) {
                    requestFenceChanged(oldKey)
                }
            }
        }
        val toCancel =
            active.entries.filter { (_, handle) ->
                handle.subject.matches(subject) &&
                    handle.requestId == requestId &&
                    handle.requestLease != null &&
                    handle.requestLease != lease
            }
        for ((entryId, handle) in toCancel) {
            handle.cancelled.set(true)
            val removed = active.remove(entryId, handle)
            updateEntry(entryId) {
                if (it.status.terminal) {
                    it
                } else {
                    it.copy(
                        status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                        finishedAtWallMs = nowWallMs,
                        error = "请求租约已更新，已取消旧租约执行",
                    )
                }
            }
            if (removed) runCatching { handle.onCancel() }
        }
        val staleDeliveries =
            pendingDeliveries.entries.filter { (_, handle) ->
                handle.subject.matches(subject) &&
                    handle.requestId == requestId &&
                    handle.requestLease != null &&
                    handle.requestLease != lease
            }
        for ((entryId, handle) in staleDeliveries) {
            handle.cancelled.set(true)
            pendingDeliveries.remove(entryId, handle)
        }
    }

    fun registerLeaseIfAbsent(
        subject: MobileGrantSubject,
        requestId: String,
        lease: String,
    ) {
        if (lease.isBlank()) return
        latestRequestLeases.putIfAbsent(requestFenceKey(subject, requestId), MobileLeaseClaim(lease))
    }

    fun isCurrentLease(
        subject: MobileGrantSubject,
        requestId: String,
        lease: String,
    ): Boolean {
        val current = latestRequestLeases[requestFenceKey(subject, requestId)] ?: return true
        return current.lease == lease
    }

    fun isRequestRevoked(
        subject: MobileGrantSubject,
        requestId: String,
        nowWallMs: Long = clockWallMs(),
    ): Boolean {
        val key = requestFenceKey(subject, requestId)
        val memTs = revokedRequests[key]
        if (memTs != null) {
            if (nowWallMs - memTs <= REVOKED_REQUEST_TOMBSTONE_TTL_MS) return true
            revokedRequests.remove(key, memTs)
        }
        return store.isRequestRevoked(subject, requestId, nowWallMs)
    }

    private fun handlePermitsLockState(
        handle: MobileExecutionHandle,
        screenUnlocked: Boolean?,
    ): Boolean {
        if (screenUnlocked != false) return true
        val grantId = handle.grantId ?: return true
        val grant = store.grantById(handle.subject, grantId) ?: return false
        return if (handle.originalRequest.inForeground) {
            grant.allowScreenLocked
        } else {
            grant.allowBackground && grant.allowScreenLocked
        }
    }

    fun beginResultDelivery(
        handle: MobileExecutionHandle,
        nowWallMs: Long = clockWallMs(),
    ): Boolean {
        if (!isHandleValid(handle, nowWallMs)) return false
        pendingDeliveries[handle.entryId] = handle
        return if (isHandleValid(handle, nowWallMs)) {
            true
        } else {
            pendingDeliveries.remove(handle.entryId, handle)
            false
        }
    }

    fun endResultDelivery(handle: MobileExecutionHandle) {
        pendingDeliveries.remove(handle.entryId, handle)
    }

    fun hasSessionCapRequiringConfirmation(subject: MobileGrantSubject): Boolean =
        store.activeSessionScopeCap(subject)?.requirePerActionConfirmation == true

    fun hasTrackedRequest(
        subject: MobileGrantSubject,
        requestId: String,
    ): Boolean =
        active.values.any { it.subject.matches(subject) && it.requestId == requestId } ||
            pendingDeliveries.values.any { it.subject.matches(subject) && it.requestId == requestId }

    fun hasValidActiveRequest(
        subject: MobileGrantSubject,
        requestId: String,
        nowWallMs: Long = clockWallMs(),
        screenUnlocked: Boolean? = null,
    ): Boolean =
        active.values.any { handle ->
            handle.subject.matches(subject) &&
                handle.requestId == requestId &&
                isHandleValid(handle, nowWallMs) &&
                handlePermitsLockState(handle, screenUnlocked)
        } ||
            pendingDeliveries.values.any { handle ->
                handle.subject.matches(subject) &&
                    handle.requestId == requestId &&
                    isHandleValid(handle, nowWallMs) &&
                    handlePermitsLockState(handle, screenUnlocked)
            }

    fun hasValidActiveOrDeliveringForSubject(
        subject: MobileGrantSubject,
        nowWallMs: Long = clockWallMs(),
        screenUnlocked: Boolean? = null,
    ): Boolean =
        active.values.any { handle ->
            handle.subject.matches(subject) &&
                isHandleValid(handle, nowWallMs) &&
                handlePermitsLockState(handle, screenUnlocked)
        } ||
            pendingDeliveries.values.any { handle ->
                handle.subject.matches(subject) &&
                    isHandleValid(handle, nowWallMs) &&
                    handlePermitsLockState(handle, screenUnlocked)
            }

    fun recordRevokedFence(
        subject: MobileGrantSubject,
        requestIds: Collection<String>,
        nowWallMs: Long = clockWallMs(),
    ) {
        if (requestIds.isEmpty()) return
        for (id in requestIds) {
            markRevoked(subject, id, nowWallMs)
        }
        if (revokedRequests.size > MAX_REVOKED_REQUEST_TOMBSTONES * 2) {
            revokedRequests.entries.removeIf { nowWallMs - it.value > REVOKED_REQUEST_TOMBSTONE_TTL_MS }
        }
        store.recordRevokedRequests(subject, requestIds, nowWallMs)
    }

    fun begin(
        request: MobileActionAccessRequest,
        grant: MobileCapabilityGrant?,
        autonomous: Boolean,
        scopeSummary: String,
        initialStatus: MobileExecutionStatus = MobileExecutionStatus.QUEUED,
        expectedSubjectGeneration: Long? = null,
        expectedCapabilityGeneration: Long? = null,
        expectedGrant: MobileCapabilityGrant? = null,
        requestExpiresAtWallMs: Long? = null,
        requestLease: String? = null,
        onCancel: () -> Unit = {},
    ): MobileExecutionHandle? {
        if (requestLease != null && !isCurrentLease(request.subject, request.requestId, requestLease)) {
            recordStandalone(
                request = request,
                grantId = grant?.grantId,
                autonomous = autonomous,
                scopeSummary = scopeSummary,
                status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                summary = "",
                error = "请求租约已更新，拒绝执行旧租约",
            )
            return null
        }
        if (isRequestRevoked(request.subject, request.requestId, request.nowWallMs)) {
            recordStandalone(
                request = request,
                grantId = grant?.grantId,
                autonomous = autonomous,
                scopeSummary = scopeSummary,
                status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                summary = "",
                error = "请求所属授权已撤销，拒绝重放",
            )
            return null
        }
        val subjectGen = store.subjectGenerationFor(request.subject)
        val capGen = store.capabilityGenerationFor(request.subject, request.capability)
        val staleVersion =
            (requestLease != null && !acceptClaim(request.subject, request.requestId, requestLease, request.nowWallMs)) ||
                (expectedSubjectGeneration != null && subjectGen != expectedSubjectGeneration) ||
                (expectedCapabilityGeneration != null && capGen != expectedCapabilityGeneration) ||
                (expectedGrant != null && store.grantById(request.subject, expectedGrant.grantId) != expectedGrant)
        if (staleVersion) {
            recordStandalone(
                request = request,
                grantId = grant?.grantId,
                autonomous = autonomous,
                scopeSummary = scopeSummary,
                status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                summary = "",
                error = "授权版本已变更，已放弃旧判定",
            )
            return null
        }
        if (grant != null && !store.isGrantStillActive(request.subject, grant.grantId, request.nowWallMs)) {
            recordRevokedFence(request.subject, listOf(request.requestId), request.nowWallMs)
            recordStandalone(
                request = request,
                grantId = grant.grantId,
                autonomous = autonomous,
                scopeSummary = scopeSummary,
                status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                summary = "",
                error = "授权已失效或被撤销",
            )
            return null
        }
        val entryId = UUID.randomUUID().toString()
        val handle =
            MobileExecutionHandle(
                entryId = entryId,
                requestId = request.requestId,
                subject = request.subject,
                capability = request.capability,
                operation = request.operation,
                grantId = grant?.grantId,
                grantDuration = grant?.duration,
                autonomous = autonomous,
                taskId = request.taskId,
                originalRequest = request,
                capturedSubjectGeneration = subjectGen,
                capturedCapabilityGeneration = capGen,
                capturedSessionCapGeneration = store.activeSessionScopeCap(request.subject)?.generation ?: 0L,
                requestExpiresAtWallMs = requestExpiresAtWallMs,
                requestLease = requestLease,
                onCancel = onCancel,
            )
        active[entryId] = handle
        addEntry(
            MobileExecutionLedgerEntry(
                entryId = entryId,
                requestId = request.requestId,
                subject = request.subject,
                capability = request.capability,
                operation = request.operation,
                actionName = request.actionName,
                scopeSummary = scopeSummary,
                grantId = grant?.grantId,
                autonomous = autonomous,
                status = initialStatus,
                startedAtWallMs = request.nowWallMs,
            ),
        )
        // Double-check after registering to eliminate any TOCTOU window with concurrent revocation.
        if (!isHandleValid(handle, request.nowWallMs)) {
            handle.cancelled.set(true)
            recordRevokedFence(request.subject, listOf(request.requestId), request.nowWallMs)
            val removed = active.remove(entryId, handle)
            updateEntry(entryId) {
                it.copy(
                    status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                    finishedAtWallMs = clockWallMs(),
                    error = "授权已撤销，操作未开始",
                )
            }
            if (removed) runCatching { onCancel() }
            return null
        }
        return handle
    }

    fun isHandleValid(
        handle: MobileExecutionHandle,
        nowWallMs: Long = clockWallMs(),
    ): Boolean {
        if (handle.cancelled.get() || store.isRetired(handle.subject)) return false
        if (handle.requestExpiresAtWallMs != null && nowWallMs >= handle.requestExpiresAtWallMs) return false
        if (handle.requestLease != null && !isCurrentLease(handle.subject, handle.requestId, handle.requestLease)) return false
        if (isRequestRevoked(handle.subject, handle.requestId, nowWallMs)) return false
        if (store.subjectGenerationFor(handle.subject) != handle.capturedSubjectGeneration) return false
        if (store.capabilityGenerationFor(handle.subject, handle.capability) != handle.capturedCapabilityGeneration) {
            return false
        }
        val liveCapGen = store.activeSessionScopeCap(handle.subject)?.generation ?: 0L
        if (liveCapGen != handle.capturedSessionCapGeneration) return false
        val grantId = handle.grantId ?: return true
        if (handle.consumedBySelf.get()) {
            val grant = store.grantById(handle.subject, grantId) ?: return false
            return !grant.isRevoked && grant.duration != MobileGrantDuration.DENY
        }
        return store.isGrantStillActive(handle.subject, grantId, nowWallMs)
    }

    fun markAwaitingConfirmation(handle: MobileExecutionHandle): Boolean {
        if (!isHandleValid(handle)) return false
        updateEntry(handle.entryId) {
            if (it.status.terminal) it else it.copy(status = MobileExecutionStatus.AWAITING_CONFIRMATION)
        }
        return isHandleValid(handle)
    }

    fun markRunning(handle: MobileExecutionHandle): Boolean {
        if (!isHandleValid(handle)) return false
        updateEntry(handle.entryId) {
            if (it.status.terminal) it else it.copy(status = MobileExecutionStatus.RUNNING)
        }
        return isHandleValid(handle)
    }

    fun consumeOnceGrantIfNeeded(
        handle: MobileExecutionHandle,
        nowWallMs: Long = clockWallMs(),
    ): Boolean {
        if (handle.grantDuration != MobileGrantDuration.ONCE) return true
        val grantId = handle.grantId ?: return false
        return store.consumeOnceGrant(
            subject = handle.subject,
            grantId = grantId,
            nowWallMs = nowWallMs,
            onConsumedBeforeNotify = { handle.consumedBySelf.set(true) },
        )
    }

    // A platform write can finish while the user is stopping it. Keep the stop reason
    // in the status and show the local result without guessing whether the server received it.
    private fun MobileExecutionLedgerEntry.withLocalOutcome(outcome: String?): MobileExecutionLedgerEntry =
        if (outcome != null &&
            (status == MobileExecutionStatus.CANCELLED_BY_USER || status == MobileExecutionStatus.CANCELLED_BY_REVOCATION)
        ) {
            copy(summary = outcome, error = null)
        } else {
            this
        }

    fun completeSucceeded(
        handle: MobileExecutionHandle,
        summary: String,
        nowWallMs: Long = clockWallMs(),
        awaitingDelivery: Boolean = false,
        outcomeIfStopped: String? = null,
    ) {
        if (awaitingDelivery && isHandleValid(handle, nowWallMs)) {
            pendingDeliveries[handle.entryId] = handle
        }
        active.remove(handle.entryId, handle)
        if (awaitingDelivery && !isHandleValid(handle, nowWallMs)) {
            pendingDeliveries.remove(handle.entryId, handle)
        }
        updateEntry(handle.entryId) {
            if (it.status.terminal) {
                it.withLocalOutcome(outcomeIfStopped)
            } else {
                it.copy(
                    status = MobileExecutionStatus.SUCCEEDED,
                    finishedAtWallMs = nowWallMs,
                    summary = summary,
                    error = null,
                )
            }
        }
    }

    fun completeFailed(
        handle: MobileExecutionHandle,
        error: String,
        status: MobileExecutionStatus = MobileExecutionStatus.FAILED,
        nowWallMs: Long = clockWallMs(),
        awaitingDelivery: Boolean = false,
        outcomeIfStopped: String? = null,
    ) {
        if (awaitingDelivery && isHandleValid(handle, nowWallMs)) {
            pendingDeliveries[handle.entryId] = handle
        }
        active.remove(handle.entryId, handle)
        if (awaitingDelivery && !isHandleValid(handle, nowWallMs)) {
            pendingDeliveries.remove(handle.entryId, handle)
        }
        updateEntry(handle.entryId) {
            if (it.status.terminal) {
                it.withLocalOutcome(outcomeIfStopped)
            } else {
                it.copy(
                    status = status,
                    finishedAtWallMs = nowWallMs,
                    error = error,
                )
            }
        }
    }

    /** Preserves truthful local completion metadata even when stop/revocation raced after commit. */
    fun recordLocalOutcomeAfterRevocation(
        handle: MobileExecutionHandle,
        summary: String,
        nowWallMs: Long = clockWallMs(),
    ) {
        active.remove(handle.entryId, handle)
        pendingDeliveries.remove(handle.entryId, handle)
        updateEntry(handle.entryId) {
            it.copy(
                status = if (it.status.terminal) it.status else MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                finishedAtWallMs = it.finishedAtWallMs ?: nowWallMs,
                summary = summary,
                error = "本机操作已完成，但随后因停止或撤权未向服务器回报",
            )
        }
    }

    fun recordStandalone(
        request: MobileActionAccessRequest,
        grantId: String?,
        autonomous: Boolean,
        scopeSummary: String,
        status: MobileExecutionStatus,
        summary: String = "",
        error: String? = null,
    ): MobileExecutionLedgerEntry {
        val entry =
            MobileExecutionLedgerEntry(
                entryId = UUID.randomUUID().toString(),
                requestId = request.requestId,
                subject = request.subject,
                capability = request.capability,
                operation = request.operation,
                actionName = request.actionName,
                scopeSummary = scopeSummary,
                grantId = grantId,
                autonomous = autonomous,
                status = status,
                startedAtWallMs = request.nowWallMs,
                finishedAtWallMs = if (status.terminal) request.nowWallMs else null,
                summary = summary,
                error = error,
            )
        addEntry(entry)
        return entry
    }

    fun stopExecution(
        entryId: String,
        nowWallMs: Long = clockWallMs(),
    ): Boolean {
        val activeHandle = active.remove(entryId)
        val deliveryHandle = pendingDeliveries.remove(entryId)
        val handle = activeHandle ?: deliveryHandle ?: return false
        handle.cancelled.set(true)
        recordRevokedFence(handle.subject, listOf(handle.requestId), nowWallMs)
        updateEntry(entryId) {
            if (it.status.terminal) {
                it
            } else {
                it.copy(
                    status = MobileExecutionStatus.CANCELLED_BY_USER,
                    finishedAtWallMs = nowWallMs,
                    error = "用户已手动停止该操作",
                )
            }
        }
        runCatching { handle.onCancel() }
        return true
    }

    /**
     * Upserts a grant edit and immediately cancels any in-flight/queued handles for that capability
     * that are no longer authorized (e.g., edited to DENY, narrowed scope/ops, or tightened to ALWAYS_ASK).
     */
    fun updateGrant(
        grant: MobileCapabilityGrant,
        nowWallMs: Long = clockWallMs(),
        expectedGeneration: Long? = null,
        transfer: GrantTransfer? = null,
    ): Pair<MobileCapabilityGrant, Int> {
        val saved = store.upsert(grant, expectedGeneration, transfer, notify = false)
        var bumpedAndNotified = false
        val cancelled =
            try {
                val evaluator = MobileGrantPolicyEngine(store, this)
                val count =
                    cancelMatching(nowWallMs) { handle ->
                        if (!handle.subject.matches(saved.subject) || handle.capability != saved.capability) {
                            false
                        } else {
                            val recheckReq = handle.originalRequest.copy(nowWallMs = nowWallMs)
                            val localCal =
                                saved.capability == MobileCapability.CALENDAR && saved.localCalendarMutationsGranted
                            when (val decision = evaluator.evaluate(recheckReq, localCalendarHandlerEnabled = localCal)) {
                                is MobileGrantDecision.Deny -> true
                                is MobileGrantDecision.AllowAutonomous -> false
                                is MobileGrantDecision.RequireConfirmation ->
                                    handle.autonomous ||
                                        (
                                            handle.grantId == saved.grantId &&
                                                !saved.coversRequestAt(recheckReq, nowWallMs, localCalendarHandlerEnabled = localCal)
                                        ) ||
                                        (
                                            decision.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY &&
                                                recheckReq.capability == MobileCapability.CALENDAR &&
                                                recheckReq.operation == MobileOperationType.CREATE &&
                                                recheckReq.requestedCalendarIds.isEmpty()
                                        )
                            }
                        }
                    }
                if (count > 0) {
                    store.bumpCapabilityGeneration(saved.subject, saved.capability)
                    bumpedAndNotified = true
                }
                count
            } finally {
                if (!bumpedAndNotified) {
                    store.notifyChanged(saved.subject)
                }
            }
        return saved to cancelled
    }

    fun revokeGrant(
        subject: MobileGrantSubject,
        grantId: String,
        nowWallMs: Long = clockWallMs(),
        expected: MobileCapabilityGrant? = null,
    ): Int {
        val targetCapability = store.grantById(subject, grantId)?.capability
        var failure: Throwable? = null
        try {
            store.revokeGrant(subject, grantId, nowWallMs, expected, notify = false)
        } catch (changed: GrantTransferChanged) {
            throw changed
        } catch (error: Throwable) {
            failure = error
        }
        val unreadable = failure is UnreadableMobileGrantStoreException || store.isUnreadable(subject)
        val (cancelled, fenceFailure) =
            try {
                cancelMatchingBestEffort(nowWallMs) { handle ->
                    handle.subject.matches(subject) &&
                        (
                            unreadable ||
                                handle.grantId == grantId ||
                                (handle.grantId == null && targetCapability != null && handle.capability == targetCapability)
                        )
                }
            } finally {
                store.notifyChanged(subject)
            }
        (failure ?: fenceFailure)?.let { throw it }
        return cancelled
    }

    fun revokeCapability(
        subject: MobileGrantSubject,
        capability: MobileCapability,
        nowWallMs: Long = clockWallMs(),
    ): Int {
        var failure: Throwable? = null
        try {
            store.revokeCapability(subject, capability, nowWallMs, notify = false)
        } catch (error: Throwable) {
            failure = error
        }
        val unreadable = failure is UnreadableMobileGrantStoreException || store.isUnreadable(subject)
        val (cancelled, fenceFailure) =
            try {
                cancelMatchingBestEffort(nowWallMs) { handle ->
                    handle.subject.matches(subject) && (unreadable || handle.capability == capability)
                }
            } finally {
                store.notifyChanged(subject)
            }
        (failure ?: fenceFailure)?.let { throw it }
        return cancelled
    }

    fun revokeTask(
        subject: MobileGrantSubject,
        taskId: String,
        nowWallMs: Long = clockWallMs(),
    ): Int {
        var failure: Throwable? = null
        val revokedIds =
            try {
                store.revokeTask(subject, taskId, nowWallMs, notify = false)
            } catch (error: Throwable) {
                failure = error
                emptySet()
            }
        val unreadable = failure is UnreadableMobileGrantStoreException || store.isUnreadable(subject)
        val (cancelled, fenceFailure) =
            try {
                cancelMatchingBestEffort(nowWallMs) { handle ->
                    handle.subject.matches(subject) &&
                        (unreadable || handle.grantId in revokedIds || (handle.taskId != null && handle.taskId == taskId))
                }
            } finally {
                store.notifyChanged(subject)
            }
        (failure ?: fenceFailure)?.let { throw it }
        return cancelled
    }

    internal fun resetCorruptedSubjectForEmptyPairing(
        subject: MobileGrantSubject,
        revokedRequestIds: Collection<String> = emptySet(),
        nowWallMs: Long = clockWallMs(),
    ): Long {
        check(store.canResetCorruptedSubject(subject)) {
            "仅允许重置已损坏的授权记录，不会重置健康授权"
        }
        val (cancelledIds, _) = cancelHandlesOnly(nowWallMs) { it.subject.matches(subject) }
        val keyPrefix = "${subject.storageKey()}\u0000"
        val inMemoryIds =
            revokedRequests.entries
                .filter { (key, ts) ->
                    key.startsWith(keyPrefix) && nowWallMs - ts <= REVOKED_REQUEST_TOMBSTONE_TTL_MS
                }.map { it.key.removePrefix(keyPrefix) }
        val allRevokedIds =
            buildSet {
                revokedRequestIds.filter(String::isNotBlank).forEach(::add)
                cancelledIds.filter(String::isNotBlank).forEach(::add)
                inMemoryIds.filter(String::isNotBlank).forEach(::add)
            }
        for (id in allRevokedIds) {
            markRevoked(subject, id, nowWallMs)
        }
        return store.resetCorruptedSubjectForEmptyPairing(
            subject = subject,
            revokedRequestIds = allRevokedIds,
            nowWallMs = nowWallMs,
        )
    }

    /**
     * Fences pending receipt IDs in memory and always executes subject revocation/cancellation
     * even when persisting tombstones fails (e.g., corrupted store). Returns the first failure.
     */
    internal fun fenceAndRevokeSubjectForWithdrawal(
        subject: MobileGrantSubject,
        pendingRequestIds: Collection<String> = emptySet(),
        nowWallMs: Long = clockWallMs(),
    ): Throwable? {
        var firstFailure: Throwable? = null
        val cleanPending = pendingRequestIds.filter(String::isNotBlank)
        for (id in cleanPending) {
            markRevoked(subject, id, nowWallMs)
        }
        if (cleanPending.isNotEmpty()) {
            runCatching { store.recordRevokedRequests(subject, cleanPending, nowWallMs) }
                .onFailure { firstFailure = it }
        }
        runCatching { revokeSubject(subject, nowWallMs) }
            .onFailure { if (firstFailure == null) firstFailure = it }
        return firstFailure
    }

    internal fun retireSubject(
        subject: MobileGrantSubject,
        nowWallMs: Long = clockWallMs(),
    ) {
        try {
            store.retire(subject, nowWallMs)
        } finally {
            cancelMatching(nowWallMs) { it.subject.matches(subject) }
        }
    }

    fun revokeSubject(
        subject: MobileGrantSubject,
        nowWallMs: Long = clockWallMs(),
    ): Int {
        var failure: Throwable? = null
        try {
            store.revokeSubject(subject, nowWallMs, notify = false)
        } catch (error: Throwable) {
            failure = error
        }
        val (cancelled, fenceFailure) =
            try {
                cancelMatchingBestEffort(nowWallMs) { it.subject.matches(subject) }
            } finally {
                store.notifyChanged(subject)
            }
        (failure ?: fenceFailure)?.let { throw it }
        return cancelled
    }

    fun revokeAll(nowWallMs: Long = clockWallMs()): Int {
        var failure: Throwable? = null
        try {
            store.revokeAll(nowWallMs, notify = false)
        } catch (error: Throwable) {
            failure = error
        }
        val (cancelled, fenceFailure) =
            try {
                cancelMatchingBestEffort(nowWallMs) { true }
            } finally {
                store.notifyChanged(null)
            }
        (failure ?: fenceFailure)?.let { throw it }
        return cancelled
    }

    internal fun activateSessionScopeCap(
        subject: MobileGrantSubject,
        cap: MobileSessionScopeCap,
        nowWallMs: Long = clockWallMs(),
    ): MobileSessionScopeCap {
        val activeCap = store.activateSessionScopeCap(subject, cap)
        cancelMatching(nowWallMs) { handle ->
            handle.subject.matches(subject) && handle.capturedSessionCapGeneration != activeCap.generation
        }
        return activeCap
    }

    internal fun clearSessionScopeCap(
        subject: MobileGrantSubject,
        expectedGeneration: Long,
        nowWallMs: Long = clockWallMs(),
    ) {
        if (store.clearSessionScopeCap(subject, expectedGeneration)) {
            cancelMatching(nowWallMs) { handle ->
                handle.subject.matches(subject) && handle.capturedSessionCapGeneration == expectedGeneration
            }
        }
    }

    fun entriesFor(subject: MobileGrantSubject): List<MobileExecutionLedgerEntry> =
        synchronized(ledgerLock) {
            ledgerEntries.filter { it.subject.matches(subject) }.reversed()
        }

    fun activeEntriesFor(subject: MobileGrantSubject): List<MobileExecutionLedgerEntry> =
        synchronized(ledgerLock) {
            ledgerEntries.filter { it.subject.matches(subject) && !it.status.terminal }.reversed()
        }

    fun activeCount(): Int = active.size

    private fun cancelHandlesOnly(
        nowWallMs: Long,
        predicate: (MobileExecutionHandle) -> Boolean,
    ): Pair<List<String>, Map<MobileGrantSubject, List<String>>> {
        val matched =
            buildMap {
                active.values.filter(predicate).forEach { put(it.entryId, it) }
                pendingDeliveries.values.filter(predicate).forEach { put(it.entryId, it) }
            }.values
        val bySubject = linkedMapOf<MobileGrantSubject, MutableList<String>>()
        val cancelledIds = mutableListOf<String>()
        for (handle in matched) {
            handle.cancelled.set(true)
            bySubject.getOrPut(handle.subject) { mutableListOf() }.add(handle.requestId)
            val removedActive = active.remove(handle.entryId, handle)
            val removedDelivery = pendingDeliveries.remove(handle.entryId, handle)
            if (removedActive || removedDelivery) {
                cancelledIds.add(handle.requestId)
                updateEntry(handle.entryId) {
                    if (it.status.terminal) {
                        it
                    } else {
                        it.copy(
                            status = MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                            finishedAtWallMs = nowWallMs,
                            error = "授权已撤销，操作立即停止",
                        )
                    }
                }
                runCatching { handle.onCancel() }
            }
        }
        return cancelledIds to bySubject
    }

    private fun cancelMatchingBestEffort(
        nowWallMs: Long,
        predicate: (MobileExecutionHandle) -> Boolean,
    ): Pair<Int, Throwable?> {
        val (cancelledIds, bySubject) = cancelHandlesOnly(nowWallMs, predicate)
        var firstFailure: Throwable? = null
        bySubject.forEach { (subject, requestIds) ->
            for (id in requestIds) {
                markRevoked(subject, id, nowWallMs)
            }
            if (revokedRequests.size > MAX_REVOKED_REQUEST_TOMBSTONES * 2) {
                revokedRequests.entries.removeIf { nowWallMs - it.value > REVOKED_REQUEST_TOMBSTONE_TTL_MS }
            }
            runCatching { store.recordRevokedRequests(subject, requestIds, nowWallMs) }
                .onFailure { if (firstFailure == null) firstFailure = it }
        }
        return cancelledIds.size to firstFailure
    }

    private fun cancelMatching(
        nowWallMs: Long,
        predicate: (MobileExecutionHandle) -> Boolean,
    ): Int {
        val (cancelledCount, firstFailure) = cancelMatchingBestEffort(nowWallMs, predicate)
        firstFailure?.let { throw it }
        return cancelledCount
    }

    private fun addEntry(entry: MobileExecutionLedgerEntry) {
        synchronized(ledgerLock) {
            ledgerEntries.addLast(entry)
            while (ledgerEntries.size > MAX_EXECUTION_LEDGER_ENTRIES) {
                ledgerEntries.removeFirst()
            }
            _ledgerFlow.value = ledgerEntries.toList().reversed()
        }
    }

    private fun updateEntry(
        entryId: String,
        transform: (MobileExecutionLedgerEntry) -> MobileExecutionLedgerEntry,
    ) {
        synchronized(ledgerLock) {
            val idx = ledgerEntries.indexOfFirst { it.entryId == entryId }
            if (idx >= 0) {
                val list = ledgerEntries.toMutableList()
                list[idx] = transform(list[idx])
                ledgerEntries.clear()
                ledgerEntries.addAll(list)
                _ledgerFlow.value = ledgerEntries.toList().reversed()
            }
        }
    }
}

internal data class ConnectorCalendarAlias(
    val id: String,
    val title: String,
    val writable: Boolean,
)

internal enum class ConnectorWireSyncAction {
    SKIP_UNCHANGED,
    SYNC_IMMEDIATELY,
    DEFER_UNTIL_IDLE,
}

/**
 * Translates active V.2 grants into the exact hermes-mobile-app-connector v2.0.4 PUT /devices/{id} payload.
 * Supports combining multiple grants (calendar, reminders, alarms, location, contacts, health) in one registration,
 * honors explicit DENY overrides, and expands allCalendars against availableCalendars.
 */
internal data class ConnectorWireRegistration(
    val grants: Set<String>,
    val calendarAliases: List<ConnectorCalendarAlias> = emptyList(),
    val healthMetrics: Set<String> = emptySet(),
    val healthWriteMetrics: Set<String> = emptySet(),
    val contactFields: Set<String> = emptySet(),
    val features: Set<String> = emptySet(),
) {
    init {
        require(grants.all { it in UPSTREAM_CONNECTOR_GRANTS }) { "Unsupported connector grant in $grants" }
        require(grants.size <= 16) { "Connector supports at most 16 grants" }
        require(calendarAliases.size <= 128) { "Connector supports at most 128 calendars" }
        require(healthMetrics.all { it in UPSTREAM_HEALTH_ALL_METRICS }) { "Unsupported health metric" }
        require(healthWriteMetrics.all { it in UPSTREAM_HEALTH_WRITE_METRICS }) { "Unsupported health write metric" }
        require(contactFields.all { it in UPSTREAM_CONTACT_FIELDS }) { "Unsupported contact field" }
        require(features.all { it in UPSTREAM_CONNECTOR_FEATURES }) { "Unsupported connector feature" }
    }

    /** Canonical comparison so local-only policy changes (e.g. confirmation mode) never trigger redundant PUTs. */
    fun canonicalKey(): String {
        val sortedCalendars =
            calendarAliases.sortedWith(
                compareBy<ConnectorCalendarAlias> { it.id }
                    .thenBy { it.title }
                    .thenBy { it.writable },
            )
        val obj =
            JSONObject()
                .put("grants", JSONArray(grants.sorted()))
                .put(
                    "calendars",
                    JSONArray(
                        sortedCalendars.map {
                            JSONObject().put("id", it.id).put("title", it.title).put("writable", it.writable)
                        },
                    ),
                ).put("health_metrics", JSONArray(healthMetrics.sorted()))
                .put("health_write_metrics", JSONArray(healthWriteMetrics.sorted()))
                .put("contact_fields", JSONArray(contactFields.sorted()))
                .put("features", JSONArray(features.sorted()))
        return phoneTextDigest(obj.toString())
    }

    fun isNarrowerThan(previous: ConnectorWireRegistration): Boolean {
        if (!grants.containsAll(previous.grants)) return true
        if (!features.containsAll(previous.features)) return true
        if (!healthMetrics.containsAll(previous.healthMetrics)) return true
        if (!healthWriteMetrics.containsAll(previous.healthWriteMetrics)) return true
        if (!contactFields.containsAll(previous.contactFields)) return true
        val currentCalendars = calendarAliases.associateBy { it.id }
        for (oldCal in previous.calendarAliases) {
            val nextCal = currentCalendars[oldCal.id] ?: return true
            if (oldCal.writable && !nextCal.writable) return true
        }
        return false
    }

    /**
     * Prevents gratuitous PUT /devices/{id} scope-churn that causes upstream bridge.db to cancel active turns:
     * - Unchanged wire state -> SKIP_UNCHANGED
     * - Revocation or scope narrowing -> SYNC_IMMEDIATELY (safety first)
     * - Additive expansion during in-flight requests -> DEFER_UNTIL_IDLE
     */
    fun planRemoteSync(
        previous: ConnectorWireRegistration?,
        hasInFlightRequests: Boolean,
    ): ConnectorWireSyncAction {
        if (previous != null && canonicalKey() == previous.canonicalKey()) {
            return ConnectorWireSyncAction.SKIP_UNCHANGED
        }
        if (previous == null || isNarrowerThan(previous) || !hasInFlightRequests) {
            return ConnectorWireSyncAction.SYNC_IMMEDIATELY
        }
        return ConnectorWireSyncAction.DEFER_UNTIL_IDLE
    }

    fun toJson(
        deviceName: String = "Hermes Android",
        token: String,
    ): JSONObject {
        require(deviceName.length in 1..128)
        require(token.length in 32..128)
        val calendarIds = JSONArray()
        val calendars = JSONArray()
        for (alias in calendarAliases) {
            calendarIds.put(alias.id)
            calendars.put(
                JSONObject()
                    .put("id", alias.id)
                    .put("title", alias.title.take(300))
                    .put("writable", alias.writable),
            )
        }
        val scope =
            JSONObject()
                .put("calendar_ids", calendarIds)
                .put("calendars", calendars)
                .put("health_metrics", JSONArray(healthMetrics.sorted()))
                .put("health_write_metrics", JSONArray(healthWriteMetrics.sorted()))
                .put("contact_fields", JSONArray(contactFields.sorted()))
        return JSONObject()
            .put("name", deviceName)
            .put("token", token)
            .put("grants", JSONArray(grants.sorted()))
            .put("scope", scope)
            .put("features", JSONArray(features.sorted()))
    }

    companion object {
        fun empty(): ConnectorWireRegistration = ConnectorWireRegistration(emptySet())

        fun fromActiveGrants(
            grants: List<MobileCapabilityGrant>,
            availableCalendarIds: Set<String> = emptySet(),
            calendarAliasResolver: (String, Boolean) -> ConnectorCalendarAlias = { id, writable ->
                ConnectorCalendarAlias(id, if (writable) "已授权日历" else "手机日历", writable)
            },
            writableCalendarIds: Set<String>? = null,
            nowWallMs: Long? = null,
        ): ConnectorWireRegistration {
            val live =
                grants.filter {
                    !it.isRevoked &&
                        !it.isConsumed &&
                        (nowWallMs == null || !it.isExpired(nowWallMs))
                }
            val deniedByCap = mutableMapOf<MobileCapability, MutableSet<MobileOperationType>>()
            val deniedWholeCap = mutableSetOf<MobileCapability>()
            for (deny in live.filter { it.duration == MobileGrantDuration.DENY }) {
                if (deny.allowedOperations.isEmpty()) {
                    deniedWholeCap.add(deny.capability)
                } else {
                    deniedByCap.getOrPut(deny.capability) { mutableSetOf() }.addAll(deny.allowedOperations)
                }
            }

            fun isDenied(
                cap: MobileCapability,
                op: MobileOperationType,
            ): Boolean = cap in deniedWholeCap || deniedByCap[cap]?.contains(op) == true

            // Connector v2.0.4 requests carry no task_id/session_id, so DURING_TASK grants cannot
            // match on the wire and must never be published to PUT /devices/{id}.
            val active =
                live.filter {
                    it.duration != MobileGrantDuration.DENY &&
                        it.duration != MobileGrantDuration.DURING_TASK
                }
            val wireGrants = linkedSetOf<String>()
            val calendarMap = linkedMapOf<String, ConnectorCalendarAlias>()
            var anyCalendarRead = false
            var anyCalendarWrite = false
            val healthRead = linkedSetOf<String>()
            val healthWrite = linkedSetOf<String>()
            val contactFields = linkedSetOf<String>()
            val features = linkedSetOf<String>()

            for (grant in active) {
                val effectiveOps = grant.effectiveSupportedOperations().filterNot { isDenied(grant.capability, it) }.toSet()
                if (effectiveOps.isEmpty()) continue
                when (grant.capability) {
                    MobileCapability.CALENDAR -> {
                        val canRead = MobileOperationType.READ in effectiveOps
                        // Upstream connector v2.0.4 maps only `calendar.create` to `calendar.write`;
                        // UPDATE/DELETE-only grants must NOT advertise `calendar.write`.
                        val canWrite = MobileOperationType.CREATE in effectiveOps
                        if (!canRead && !canWrite) continue
                        val targetCalendars =
                            if (grant.dataScope.allCalendars) {
                                grant.dataScope.calendarIds + availableCalendarIds
                            } else {
                                grant.dataScope.calendarIds
                            }
                        for (calId in targetCalendars) {
                            if (calId !in calendarMap && calendarMap.size >= 128) break
                            val existing = calendarMap[calId]
                            val osAllowsWrite = writableCalendarIds != null && calId in writableCalendarIds
                            val requestedWritable = (existing?.writable == true) || (canWrite && osAllowsWrite)
                            val resolved = calendarAliasResolver(calId, requestedWritable)
                            val effectiveAlias =
                                if (!osAllowsWrite && resolved.writable) {
                                    resolved.copy(writable = false)
                                } else {
                                    resolved
                                }
                            if (existing == null && !canRead && !effectiveAlias.writable) continue
                            calendarMap[calId] =
                                if (existing != null && existing.writable && !effectiveAlias.writable && osAllowsWrite) {
                                    effectiveAlias.copy(writable = true)
                                } else {
                                    effectiveAlias
                                }
                            if (canRead) anyCalendarRead = true
                            if (canWrite && calendarMap[calId]?.writable == true) anyCalendarWrite = true
                        }
                    }
                    MobileCapability.REMINDERS -> {
                        val canRead = MobileOperationType.READ in effectiveOps
                        val canCreate = MobileOperationType.CREATE in effectiveOps
                        val canUpdate = MobileOperationType.UPDATE in effectiveOps
                        val canDelete = MobileOperationType.DELETE in effectiveOps
                        if (canRead) {
                            wireGrants.add("reminders.read")
                            wireGrants.add("alarms.manage")
                            features.add("reminders.query")
                        }
                        if (canCreate) {
                            wireGrants.add("reminders.write")
                            wireGrants.add("alarms.manage")
                            features.add("reminders.query")
                        }
                        if (canUpdate) {
                            wireGrants.add("reminders.write")
                            features.add("reminders.update")
                        }
                        if (canDelete) {
                            wireGrants.add("alarms.manage")
                        }
                    }
                    MobileCapability.LOCATION -> {
                        if (MobileOperationType.READ in effectiveOps &&
                            grant.dataScope.locationPrecision != LocationScopePrecision.NONE
                        ) {
                            wireGrants.add("location.read")
                        }
                    }
                    MobileCapability.CONTACTS -> {
                        val validFields = grant.dataScope.contactFields.intersect(UPSTREAM_CONTACT_FIELDS)
                        if (MobileOperationType.READ in effectiveOps && validFields.isNotEmpty()) {
                            wireGrants.add("contacts.read")
                            contactFields.addAll(validFields)
                        }
                    }
                    MobileCapability.HEALTH -> {
                        val validRead = grant.dataScope.healthReadMetrics.intersect(ANDROID_HEALTH_CONNECT_METRICS)
                        val validWrite = grant.dataScope.healthWriteMetrics.intersect(UPSTREAM_HEALTH_WRITE_METRICS)
                        if (MobileOperationType.READ in effectiveOps && validRead.isNotEmpty()) {
                            wireGrants.add("health.read")
                            healthRead.addAll(validRead)
                        }
                        if (MobileOperationType.CREATE in effectiveOps && validWrite.isNotEmpty()) {
                            wireGrants.add("health.write")
                            healthWrite.addAll(validWrite)
                        }
                    }
                    MobileCapability.FILES,
                    MobileCapability.NOTIFICATIONS,
                    MobileCapability.DEVICE_EXECUTION,
                    -> Unit
                }
            }
            if (anyCalendarRead && calendarMap.isNotEmpty()) {
                wireGrants.add("calendar.read")
            }
            if (anyCalendarWrite && calendarMap.values.any { it.writable }) {
                wireGrants.add("calendar.write")
            }
            return ConnectorWireRegistration(
                grants = wireGrants,
                calendarAliases = calendarMap.values.toList(),
                healthMetrics = healthRead,
                healthWriteMetrics = healthWrite,
                contactFields = contactFields,
                features = features,
            )
        }
    }
}

private fun JSONObject.optStringSet(key: String): Set<String> {
    val array = optJSONArray(key) ?: return emptySet()
    val result = linkedSetOf<String>()
    for (i in 0 until array.length()) {
        val value = array.opt(i) as? String
        if (!value.isNullOrBlank()) result.add(value)
    }
    return result
}

private fun JSONObject.optPositiveInt(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val value = opt(key) as? Number ?: return null
    val asInt = value.toInt()
    return asInt.takeIf { it > 0 && value.toDouble() == asInt.toDouble() }
}

private fun JSONObject.optPositiveLong(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    val value = opt(key) as? Number ?: return null
    val asLong = value.toLong()
    return asLong.takeIf { it > 0L }
}

private fun JSONObject.optLongOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return (opt(key) as? Number)?.toLong()
}

private fun JSONObject.optNonBlankString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return (opt(key) as? String)?.takeIf { it.isNotBlank() }
}

internal data class MobileSessionScopeCap(
    val generation: Long = 0L,
    val allowedOperations: Set<String>,
    val allowedCapabilities: Set<MobileCapability>,
    val allowedCalendarIds: Set<String> = emptySet(),
    val calendarFingerprint: String? = null,
    val calendarAlias: String? = null,
    val calendarLabel: String? = null,
    val maxCalendarDetailLevel: CalendarDetailLevel? = null,
    val requirePerActionConfirmation: Boolean = true,
    val allowBackground: Boolean = false,
) {
    fun toWireRegistration(): ConnectorWireRegistration {
        val grants = linkedSetOf<String>()
        val aliases = mutableListOf<ConnectorCalendarAlias>()
        val canReadCal = "calendar.events" in allowedOperations && allowedCalendarIds.isNotEmpty()
        val canWriteCal = "calendar.create" in allowedOperations && allowedCalendarIds.isNotEmpty()
        if (canReadCal) grants.add("calendar.read")
        if (canWriteCal) grants.add("calendar.write")
        if (canReadCal || canWriteCal) {
            for (calId in allowedCalendarIds.sorted()) {
                aliases.add(
                    ConnectorCalendarAlias(
                        id = if (allowedCalendarIds.size == 1 && !calendarAlias.isNullOrBlank()) calendarAlias else calId,
                        title = if (canWriteCal) (calendarLabel ?: "指定日历") else "手机忙闲",
                        writable = canWriteCal,
                    ),
                )
            }
        }
        if ("location.current" in allowedOperations) grants.add("location.read")
        if (allowedOperations.any { it.startsWith("alarms.") || it == "timers.start" }) grants.add("alarms.manage")
        return ConnectorWireRegistration(
            grants = grants,
            calendarAliases = aliases,
        )
    }
}

/**
 * Returns `true` only when no permitting grants remain solely because a `ONCE` grant was naturally
 * consumed (never retired, never `DENY`, no revocation at or after consumption, and any earlier
 * revocation was already confirmed synced before this depletion).
 */
internal fun isNaturalOnceDepletionWithoutRevocation(
    store: MobileGrantStore,
    subject: MobileGrantSubject,
    nowWallMs: Long = System.currentTimeMillis(),
    lastConfirmedSyncWallMs: Long? = null,
): Boolean {
    if (store.isRetired(subject) || hasAnyPermittingGrant(store, subject, nowWallMs)) return false
    val all = store.grantsFor(subject, includeInactive = true, nowWallMs = nowWallMs)
    if (all.isEmpty() || all.any { !it.isRevoked && it.duration == MobileGrantDuration.DENY }) return false
    val latestConsumed =
        all
            .filter { it.duration == MobileGrantDuration.ONCE && !it.isRevoked && it.consumedAtWallMs != null }
            .maxOfOrNull { it.consumedAtWallMs ?: Long.MIN_VALUE }
            ?: return false
    val latestRevoked =
        all
            .filter { it.isRevoked }
            .maxOfOrNull { it.revokedAtWallMs ?: Long.MAX_VALUE }
            ?: Long.MIN_VALUE
    if (latestRevoked != Long.MIN_VALUE) {
        if (lastConfirmedSyncWallMs == null || latestRevoked >= lastConfirmedSyncWallMs) return false
    }
    return latestConsumed > latestRevoked
}
