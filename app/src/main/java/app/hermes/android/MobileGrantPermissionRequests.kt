package app.hermes.android

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

private const val GRANT_PERMISSION_PROMPT_HISTORY_PREFS = "mobile_grant_perm_prompt_history_v1"

internal enum class RuntimePermissionState {
    GRANTED,
    NOT_REQUESTED,
    DENIED_RETRYABLE,
    PERMANENTLY_DENIED,
    UNAVAILABLE,
}

internal fun classifyRuntimePermissionState(
    granted: Boolean,
    shouldShowRationale: Boolean,
    previouslyRequested: Boolean,
    available: Boolean = true,
): RuntimePermissionState =
    when {
        !available -> RuntimePermissionState.UNAVAILABLE
        granted -> RuntimePermissionState.GRANTED
        shouldShowRationale -> RuntimePermissionState.DENIED_RETRYABLE
        previouslyRequested -> RuntimePermissionState.PERMANENTLY_DENIED
        else -> RuntimePermissionState.NOT_REQUESTED
    }

internal sealed interface GrantPermissionActionKind {
    data object None : GrantPermissionActionKind

    data class RequestRuntimePermissions(
        val permissions: List<String>,
    ) : GrantPermissionActionKind

    data class RequestHealthConnectPermissions(
        val permissions: Set<String>,
    ) : GrantPermissionActionKind

    data class OpenSystemSettings(
        val request: SystemPermissionRequest,
    ) : GrantPermissionActionKind

    data object OpenLocationSettings : GrantPermissionActionKind

    data object PickSharedFolder : GrantPermissionActionKind
}

@Immutable
internal data class GrantPermissionItem(
    val id: String,
    val title: String,
    val state: RuntimePermissionState,
    val statusLabel: String,
    val detail: String,
    val actionLabel: String? = null,
    val action: GrantPermissionActionKind = GrantPermissionActionKind.None,
    val fallbackGuidance: String? = null,
    val requiredForSelectedConfig: Boolean = true,
)

@Immutable
internal data class MobileGrantOsPermissionSnapshot(
    val calendarReadGranted: Boolean = false,
    val calendarWriteGranted: Boolean = false,
    val contactsReadGranted: Boolean = false,
    val locationServiceEnabled: Boolean = true,
    val locationCoarseGranted: Boolean = false,
    val locationFineGranted: Boolean = false,
    val postNotificationsGranted: Boolean = false,
    val reminderChannelEnabled: Boolean = true,
    val exactAlarmGranted: Boolean = false,
    val allFilesAccessGranted: Boolean = false,
    val accessibilityServiceEnabled: Boolean = false,
    val healthConnectAvailability: HealthConnectAvailability = HealthConnectAvailability.Unavailable,
    val healthConnectGrantedPermissions: Set<String> = emptySet(),
    val healthConnectPermissionsLoaded: Boolean = false,
    val healthConnectLoadError: String? = null,
    val localConnectedHealthSources: List<String> = emptyList(),
    val localConnectedHealthSourcesLoaded: Boolean = false,
    val localConnectedHealthSourcesError: String? = null,
    val rationalePermissions: Set<String> = emptySet(),
    val requestedPermissions: Set<String> = emptySet(),
)

internal fun missingWritableFolderLabels(
    fileRoots: Set<String>,
    persistedReadWriteUris: Set<String>?,
): List<String> {
    if (fileRoots.isEmpty()) return emptyList()
    val roots = fileRoots.sorted()
    val missing =
        if (persistedReadWriteUris == null) {
            roots
        } else {
            roots.filterNot { it in persistedReadWriteUris }
        }
    return missing.map(::formatSafFolderLabel).distinct()
}

internal fun formatSafFolderLabel(raw: String): String {
    val decoded =
        runCatching { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) }
            .getOrDefault(raw)
            .trim()
    if (decoded.isEmpty()) return "授权文件夹"
    val afterTree =
        if (decoded.contains("/tree/")) {
            decoded.substringAfterLast("/tree/").substringBefore("/document/")
        } else {
            decoded
        }
    if (afterTree.equals("primary:", ignoreCase = true) || afterTree.equals("primary", ignoreCase = true)) {
        return "内部存储"
    }
    val afterColon = afterTree.substringAfterLast(':').trim('/', ' ')
    val candidate =
        when {
            afterColon.isNotEmpty() -> afterColon.substringAfterLast('/')
            afterTree.contains('/') -> afterTree.substringAfterLast('/')
            else -> afterTree
        }.trim()
    return when {
        candidate.isEmpty() -> "授权文件夹"
        candidate.equals("primary", ignoreCase = true) -> "内部存储"
        else -> candidate
    }
}

internal fun formatLocalHealthSourceLabels(
    sources: List<String>,
    labelResolver: (String) -> String? = { null },
): List<String> =
    sources
        .mapNotNull { pkg ->
            val trimmed = pkg.trim()
            if (trimmed.isEmpty()) {
                null
            } else {
                labelResolver(trimmed)?.trim()?.takeIf(String::isNotEmpty) ?: trimmed
            }
        }.distinct()
        .sorted()

internal data class HealthConnectUiProbeState(
    val grantedPermissions: Set<String> = emptySet(),
    val permissionsLoaded: Boolean = false,
    val loadError: String? = null,
    val localConnectedSources: List<String> = emptyList(),
    val localConnectedSourcesLoaded: Boolean = false,
    val localConnectedSourcesError: String? = null,
)

/**
 * Queries Health Connect permission status and local-only connected source packages for UI display.
 * Returned source names MUST stay on-device and never be forwarded to the remote Agent.
 */
internal suspend fun readHealthConnectUiState(
    sdkStatusProvider: () -> Int,
    grantedPermissionsProvider: suspend () -> Set<String>,
    localSourcesProvider: suspend () -> List<String>,
    labelResolver: (String) -> String? = { null },
): HealthConnectUiProbeState {
    val status =
        try {
            sdkStatusProvider()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val message = "无法检测 Health Connect 状态，请稍后重试或前往系统设置查看。"
            return HealthConnectUiProbeState(
                permissionsLoaded = false,
                loadError = message,
                localConnectedSourcesLoaded = false,
                localConnectedSourcesError = message,
            )
        }
    if (status != HealthConnectClient.SDK_AVAILABLE) {
        return HealthConnectUiProbeState(
            grantedPermissions = emptySet(),
            permissionsLoaded = true,
            loadError = null,
            localConnectedSources = emptyList(),
            localConnectedSourcesLoaded = true,
            localConnectedSourcesError = null,
        )
    }
    val granted =
        try {
            grantedPermissionsProvider()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val message = "读取 Health Connect 权限状态失败，未按已加载处理，请返回重试或前往 Health Connect 查看。"
            return HealthConnectUiProbeState(
                permissionsLoaded = false,
                loadError = message,
                localConnectedSourcesLoaded = false,
                localConnectedSourcesError = message,
            )
        }
    val hasReadableMetric =
        HEALTH_ANDROID_SUPPORTED_METRICS.any { HealthConnectPermissionCatalog.hasReadPermissionForMetric(it, granted) }
    if (!hasReadableMetric) {
        return HealthConnectUiProbeState(
            grantedPermissions = granted,
            permissionsLoaded = true,
            loadError = null,
            localConnectedSources = emptyList(),
            localConnectedSourcesLoaded = true,
            localConnectedSourcesError = null,
        )
    }
    return try {
        val rawSources = localSourcesProvider()
        HealthConnectUiProbeState(
            grantedPermissions = granted,
            permissionsLoaded = true,
            loadError = null,
            localConnectedSources = formatLocalHealthSourceLabels(rawSources, labelResolver),
            localConnectedSourcesLoaded = true,
            localConnectedSourcesError = null,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HealthConnectUiProbeState(
            grantedPermissions = granted,
            permissionsLoaded = true,
            loadError = null,
            localConnectedSources = emptyList(),
            localConnectedSourcesLoaded = false,
            localConnectedSourcesError = "读取本机健康数据来源失败，请返回重试或前往 Health Connect 查看。",
        )
    }
}

internal fun contactFieldLabelZh(field: String): String =
    when (field.trim().lowercase()) {
        "phone" -> "电话"
        "email" -> "邮箱"
        "birthday" -> "生日"
        "address" -> "地址"
        else -> field
    }

internal fun healthMetricLabelZh(metric: String): String =
    when (metric.trim().lowercase()) {
        "steps" -> "步数"
        "walking_running_distance" -> "步行/跑步距离"
        "cycling_distance" -> "骑行距离"
        "flights_climbed" -> "已爬楼层"
        "active_energy" -> "活动能量"
        "resting_energy" -> "静息能量"
        "exercise_minutes" -> "锻炼时长"
        "stand_minutes" -> "站立分钟"
        "heart_rate" -> "心率"
        "resting_heart_rate" -> "静息心率"
        "walking_heart_rate" -> "步行心率"
        "heart_rate_variability" -> "心率变异性 (HRV)"
        "vo2_max" -> "最大摄氧量"
        "respiratory_rate" -> "呼吸频率"
        "blood_oxygen" -> "血氧饱和度"
        "blood_pressure" -> "血压"
        "blood_glucose" -> "血糖"
        "wrist_temperature" -> "皮肤温度"
        "weight" -> "体重"
        "body_fat" -> "体脂率"
        "lean_body_mass" -> "去脂体重"
        "body_mass_index" -> "身体质量指数 (BMI)"
        "height" -> "身高"
        "sleep" -> "睡眠"
        "mindful_minutes" -> "正念冥想"
        "workouts" -> "运动记录"
        "dietary_energy" -> "膳食热量"
        "protein" -> "蛋白质"
        "carbohydrates" -> "碳水化合物"
        "fat" -> "脂肪"
        "sugar" -> "糖分"
        "fiber" -> "膳食纤维"
        "sodium" -> "钠"
        "caffeine" -> "咖啡因"
        "water" -> "饮水量"
        else -> metric
    }

internal fun evaluateCapabilityPermissionItems(
    capability: MobileCapability,
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    allowBackground: Boolean,
    snapshot: MobileGrantOsPermissionSnapshot,
    availableFolderRootsCount: Int = 0,
    selectedFolderWritable: Boolean = true,
    nonWritableFolderLabels: List<String> = emptyList(),
): List<GrantPermissionItem> =
    when (capability) {
        MobileCapability.CALENDAR -> evaluateCalendarPermissions(selectedOperations, snapshot)
        MobileCapability.CONTACTS -> evaluateContactsPermissions(selectedOperations, snapshot)
        MobileCapability.LOCATION -> evaluateLocationPermissions(dataScope, snapshot)
        MobileCapability.REMINDERS -> evaluateRemindersPermissions(snapshot)
        MobileCapability.HEALTH -> evaluateHealthPermissions(selectedOperations, dataScope, allowBackground, snapshot)
        MobileCapability.FILES ->
            evaluateFilesPermissions(
                selectedOperations = selectedOperations,
                dataScope = dataScope,
                snapshot = snapshot,
                availableFolderRootsCount = availableFolderRootsCount,
                selectedFolderWritable = selectedFolderWritable,
                nonWritableFolderLabels = nonWritableFolderLabels,
            )
        MobileCapability.DEVICE_EXECUTION -> evaluateScreenControlPermissions(snapshot)
        MobileCapability.NOTIFICATIONS -> emptyList()
    }

private fun evaluateScreenControlPermissions(snapshot: MobileGrantOsPermissionSnapshot): List<GrantPermissionItem> {
    val granted = snapshot.accessibilityServiceEnabled
    val state = if (granted) RuntimePermissionState.GRANTED else RuntimePermissionState.DENIED_RETRYABLE
    return listOf(
        GrantPermissionItem(
            id = "screen.accessibility",
            title = "无障碍服务",
            state = state,
            statusLabel = if (granted) "已开启" else "未开启",
            detail =
                if (granted) {
                    "已连接系统无障碍服务，可按授权范围查看与操作屏幕。"
                } else {
                    "需在系统「无障碍」中开启 Hermes 屏幕操控服务，返回后自动检测。"
                },
            actionLabel = if (granted) null else "去开启无障碍服务",
            action =
                if (granted) {
                    GrantPermissionActionKind.None
                } else {
                    GrantPermissionActionKind.OpenSystemSettings(
                        SystemPermissionRequest(SystemPermissionDestination.ACCESSIBILITY),
                    )
                },
        ),
    )
}

private fun evaluateCalendarPermissions(
    selectedOperations: Set<MobileOperationType>,
    snapshot: MobileGrantOsPermissionSnapshot,
): List<GrantPermissionItem> =
    buildList {
        val readState =
            classifyRuntimePermissionState(
                granted = snapshot.calendarReadGranted,
                shouldShowRationale = Manifest.permission.READ_CALENDAR in snapshot.rationalePermissions,
                previouslyRequested = Manifest.permission.READ_CALENDAR in snapshot.requestedPermissions,
            )
        add(
            GrantPermissionItem(
                id = "calendar.read",
                title = "日历读取权限",
                state = readState,
                statusLabel = runtimeStatusLabel(readState),
                detail =
                    when (readState) {
                        RuntimePermissionState.GRANTED -> "已获系统许可，可列出设备日历并按授权范围读取。"
                        RuntimePermissionState.PERMANENTLY_DENIED -> "系统不再弹出日历授权提示，请前往应用系统设置中手动开启日历权限，返回后将自动刷新。"
                        RuntimePermissionState.DENIED_RETRYABLE -> "上次未允许日历读取，可重新按需申请。"
                        else -> "读取日历列表与日程需要 Android 日历读取权限。"
                    },
                actionLabel =
                    when (readState) {
                        RuntimePermissionState.GRANTED -> null
                        RuntimePermissionState.PERMANENTLY_DENIED -> "前往系统设置恢复"
                        RuntimePermissionState.DENIED_RETRYABLE -> "重新申请日历读取"
                        else -> "申请日历读取权限"
                    },
                action =
                    when (readState) {
                        RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                        RuntimePermissionState.PERMANENTLY_DENIED ->
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                            )
                        else ->
                            GrantPermissionActionKind.RequestRuntimePermissions(
                                listOf(Manifest.permission.READ_CALENDAR),
                            )
                    },
                fallbackGuidance =
                    if (readState == RuntimePermissionState.GRANTED) {
                        null
                    } else {
                        "替代方式：也可在对话中手动说明日程安排，或通过日程卡片打开系统日历查看。"
                    },
            ),
        )

        if (selectedOperations.any { it.isMutating }) {
            val writeGranted = snapshot.calendarReadGranted && snapshot.calendarWriteGranted
            val writeRationale =
                Manifest.permission.WRITE_CALENDAR in snapshot.rationalePermissions ||
                    (!snapshot.calendarReadGranted && Manifest.permission.READ_CALENDAR in snapshot.rationalePermissions)
            val writeRequested = Manifest.permission.WRITE_CALENDAR in snapshot.requestedPermissions
            val writeState =
                classifyRuntimePermissionState(
                    granted = writeGranted,
                    shouldShowRationale = writeRationale,
                    previouslyRequested = writeRequested,
                )
            add(
                GrantPermissionItem(
                    id = "calendar.write",
                    title = "日历写入权限",
                    state = writeState,
                    statusLabel = runtimeStatusLabel(writeState),
                    detail =
                        when (writeState) {
                            RuntimePermissionState.GRANTED -> "已获系统许可，可修改所选可写日历中的日程。"
                            RuntimePermissionState.PERMANENTLY_DENIED -> "日历写入权限已被永久拒绝，请在应用系统设置中手动开启日历权限后返回。"
                            RuntimePermissionState.DENIED_RETRYABLE -> "上次未允许日历写入，可重新按需申请。"
                            else -> "新建、修改或删除日程需要 Android 日历读写权限。"
                        },
                    actionLabel =
                        when (writeState) {
                            RuntimePermissionState.GRANTED -> null
                            RuntimePermissionState.PERMANENTLY_DENIED -> "前往系统设置恢复"
                            RuntimePermissionState.DENIED_RETRYABLE -> "重新申请日历写入"
                            else -> "申请日历读写权限"
                        },
                    action =
                        when (writeState) {
                            RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                )
                            else ->
                                GrantPermissionActionKind.RequestRuntimePermissions(
                                    listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                                )
                        },
                    fallbackGuidance =
                        if (writeState == RuntimePermissionState.GRANTED) {
                            null
                        } else {
                            "替代方式：可仅保留日历读取授权，或通过聊天日程卡片拉起系统日历编辑器手动保存。"
                        },
                ),
            )
        }
    }

private fun evaluateContactsPermissions(
    selectedOperations: Set<MobileOperationType>,
    snapshot: MobileGrantOsPermissionSnapshot,
): List<GrantPermissionItem> {
    if (selectedOperations.isEmpty()) return emptyList()
    val state =
        classifyRuntimePermissionState(
            granted = snapshot.contactsReadGranted,
            shouldShowRationale = Manifest.permission.READ_CONTACTS in snapshot.rationalePermissions,
            previouslyRequested = Manifest.permission.READ_CONTACTS in snapshot.requestedPermissions,
        )
    return listOf(
        GrantPermissionItem(
            id = "contacts.read",
            title = "通讯录读取权限",
            state = state,
            statusLabel = runtimeStatusLabel(state),
            detail =
                when (state) {
                    RuntimePermissionState.GRANTED -> "已获系统许可，仅按关键词查询并返回下方勾选的最小字段。"
                    RuntimePermissionState.PERMANENTLY_DENIED -> "通讯录权限已被拒绝且不再弹窗，请前往应用系统设置中手动开启通讯录权限，返回后自动刷新。"
                    RuntimePermissionState.DENIED_RETRYABLE -> "上次未允许读取通讯录，可重新按需申请。"
                    else -> "按条件查询联系人需要 Android 通讯录读取权限（不会导出完整通讯录）。"
                },
            actionLabel =
                when (state) {
                    RuntimePermissionState.GRANTED -> null
                    RuntimePermissionState.PERMANENTLY_DENIED -> "前往系统设置恢复"
                    RuntimePermissionState.DENIED_RETRYABLE -> "重新申请通讯录权限"
                    else -> "申请通讯录权限"
                },
            action =
                when (state) {
                    RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                    RuntimePermissionState.PERMANENTLY_DENIED ->
                        GrantPermissionActionKind.OpenSystemSettings(
                            SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                        )
                    else ->
                        GrantPermissionActionKind.RequestRuntimePermissions(
                            listOf(Manifest.permission.READ_CONTACTS),
                        )
                },
            fallbackGuidance =
                if (state == RuntimePermissionState.GRANTED) {
                    null
                } else {
                    "替代方式：无需开放通讯录，可直接在对话中粘贴所需的联系人姓名、电话或邮箱。"
                },
        ),
    )
}

private fun evaluateLocationPermissions(
    dataScope: MobileDataScope,
    snapshot: MobileGrantOsPermissionSnapshot,
): List<GrantPermissionItem> =
    buildList {
        if (!snapshot.locationServiceEnabled) {
            add(
                GrantPermissionItem(
                    id = "location.source",
                    title = "系统定位服务开关",
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel = "系统定位已关闭",
                    detail = "设备的位置信息总开关当前已关闭，关闭期间无法采集城市或精确位置。",
                    actionLabel = "打开系统定位设置",
                    action = GrantPermissionActionKind.OpenLocationSettings,
                    fallbackGuidance = "替代方式：也可直接在对话中告知所在城市或地址。",
                ),
            )
        }
        val wantPrecise = dataScope.locationPrecision == LocationScopePrecision.PRECISE
        if (wantPrecise) {
            val partialCoarseOnly = !snapshot.locationFineGranted && snapshot.locationCoarseGranted
            val state =
                classifyRuntimePermissionState(
                    granted = snapshot.locationFineGranted,
                    shouldShowRationale = Manifest.permission.ACCESS_FINE_LOCATION in snapshot.rationalePermissions,
                    previouslyRequested = Manifest.permission.ACCESS_FINE_LOCATION in snapshot.requestedPermissions,
                )
            add(
                GrantPermissionItem(
                    id = "location.access",
                    title = "精确位置权限（仅前台）",
                    state = state,
                    statusLabel = if (partialCoarseOnly) "仅获大致位置" else runtimeStatusLabel(state),
                    detail =
                        when {
                            state == RuntimePermissionState.GRANTED ->
                                "已获系统精确位置许可（仅前台且解锁可用）。"
                            partialCoarseOnly && state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                "系统当前仅允许大致位置，需在应用系统设置中开启「精确位置」，或改选「城市 / 大约位置」。"
                            partialCoarseOnly ->
                                "系统当前仅允许大致位置，可按需申请精确位置，或直接改选「城市 / 大约位置」。"
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                "位置权限已被拒绝且不再弹窗，请前往应用系统设置中开启位置权限后返回。"
                            state == RuntimePermissionState.DENIED_RETRYABLE ->
                                "上次未允许精确位置，可重新申请或改选「城市 / 大约位置」。"
                            else ->
                                "共享精确位置需要 Android 精确位置权限（仅前台解锁可用）。"
                        },
                    actionLabel =
                        when (state) {
                            RuntimePermissionState.GRANTED -> null
                            RuntimePermissionState.PERMANENTLY_DENIED -> "前往系统设置恢复"
                            RuntimePermissionState.DENIED_RETRYABLE -> "重新申请精确位置"
                            else -> "申请精确位置权限"
                        },
                    action =
                        when (state) {
                            RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                )
                            else ->
                                GrantPermissionActionKind.RequestRuntimePermissions(
                                    listOf(
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                    ),
                                )
                        },
                    fallbackGuidance =
                        if (state == RuntimePermissionState.GRANTED) {
                            null
                        } else {
                            "替代方式：可改选「城市 / 大约位置」，或直接在对话中手动输入位置。"
                        },
                ),
            )
        } else {
            val coarseGranted = snapshot.locationCoarseGranted || snapshot.locationFineGranted
            val state =
                classifyRuntimePermissionState(
                    granted = coarseGranted,
                    shouldShowRationale = Manifest.permission.ACCESS_COARSE_LOCATION in snapshot.rationalePermissions,
                    previouslyRequested = Manifest.permission.ACCESS_COARSE_LOCATION in snapshot.requestedPermissions,
                )
            add(
                GrantPermissionItem(
                    id = "location.access",
                    title = "大致位置权限（仅前台）",
                    state = state,
                    statusLabel = runtimeStatusLabel(state),
                    detail =
                        when (state) {
                            RuntimePermissionState.GRANTED -> "已获系统位置许可，仅共享城市级别位置（仅前台且解锁可用）。"
                            RuntimePermissionState.PERMANENTLY_DENIED -> "位置权限已被拒绝且不再弹窗，请前往应用系统设置中手动开启位置权限后返回。"
                            RuntimePermissionState.DENIED_RETRYABLE -> "上次未允许位置读取，可重新按需申请。"
                            else -> "共享城市级别位置仅需申请 Android 大致位置权限，不会索要精确坐标。"
                        },
                    actionLabel =
                        when (state) {
                            RuntimePermissionState.GRANTED -> null
                            RuntimePermissionState.PERMANENTLY_DENIED -> "前往系统设置恢复"
                            RuntimePermissionState.DENIED_RETRYABLE -> "重新申请大致位置"
                            else -> "申请大致位置权限"
                        },
                    action =
                        when (state) {
                            RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                            RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                )
                            else ->
                                GrantPermissionActionKind.RequestRuntimePermissions(
                                    listOf(Manifest.permission.ACCESS_COARSE_LOCATION),
                                )
                        },
                    fallbackGuidance =
                        if (state == RuntimePermissionState.GRANTED) {
                            null
                        } else {
                            "替代方式：不开启定位权限时，可直接在对话中告知所在城市。"
                        },
                ),
            )
        }
    }

private fun evaluateRemindersPermissions(snapshot: MobileGrantOsPermissionSnapshot): List<GrantPermissionItem> =
    buildList {
        val channelBlocked = snapshot.postNotificationsGranted && !snapshot.reminderChannelEnabled
        val notifState =
            if (channelBlocked) {
                RuntimePermissionState.PERMANENTLY_DENIED
            } else {
                classifyRuntimePermissionState(
                    granted = snapshot.postNotificationsGranted && snapshot.reminderChannelEnabled,
                    shouldShowRationale = Manifest.permission.POST_NOTIFICATIONS in snapshot.rationalePermissions,
                    previouslyRequested = Manifest.permission.POST_NOTIFICATIONS in snapshot.requestedPermissions,
                )
            }
        add(
            GrantPermissionItem(
                id = "reminders.notifications",
                title = "应用提醒通知权限",
                state = notifState,
                statusLabel = if (channelBlocked) "通知渠道已关闭" else runtimeStatusLabel(notifState),
                detail =
                    when {
                        notifState == RuntimePermissionState.GRANTED ->
                            "已获系统通知与「应用计时与提醒」渠道许可，定时提醒与倒计时到期可弹出通知。"
                        channelBlocked ->
                            "「应用计时与提醒」通知渠道已在系统中关闭，请打开该通知渠道后返回。"
                        notifState == RuntimePermissionState.PERMANENTLY_DENIED ->
                            "通知权限已被拒绝且不再弹窗，请前往系统通知设置中手动开启后返回。"
                        notifState == RuntimePermissionState.DENIED_RETRYABLE ->
                            "上次未允许发送通知，可重新按需申请。"
                        else ->
                            "定时闹钟与倒计时通过本应用通知提醒，需开启通知权限（私有提醒清单无需此权限）。"
                    },
                actionLabel =
                    when {
                        notifState == RuntimePermissionState.GRANTED -> null
                        channelBlocked -> "开启提醒通知渠道"
                        notifState == RuntimePermissionState.PERMANENTLY_DENIED -> "前往通知设置恢复"
                        notifState == RuntimePermissionState.DENIED_RETRYABLE -> "重新申请通知权限"
                        else -> "申请通知权限"
                    },
                action =
                    when {
                        notifState == RuntimePermissionState.GRANTED -> GrantPermissionActionKind.None
                        channelBlocked ->
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(
                                    destination = SystemPermissionDestination.NOTIFICATION_CHANNEL,
                                    channelId = MOBILE_REMINDER_CHANNEL,
                                ),
                            )
                        notifState == RuntimePermissionState.PERMANENTLY_DENIED ->
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(SystemPermissionDestination.APP_NOTIFICATIONS),
                            )
                        else ->
                            GrantPermissionActionKind.RequestRuntimePermissions(
                                listOf(Manifest.permission.POST_NOTIFICATIONS),
                            )
                    },
                fallbackGuidance =
                    if (notifState == RuntimePermissionState.GRANTED) {
                        null
                    } else {
                        "替代方式：未开启通知时，本应用私有提醒清单仍可管理；定时闹钟与倒计时可直接在系统时钟设置。"
                    },
            ),
        )

        val alarmState =
            if (snapshot.exactAlarmGranted) {
                RuntimePermissionState.GRANTED
            } else {
                RuntimePermissionState.DENIED_RETRYABLE
            }
        add(
            GrantPermissionItem(
                id = "reminders.exact_alarm",
                title = "闹钟与提醒精确调度权限",
                state = alarmState,
                statusLabel = if (snapshot.exactAlarmGranted) "已授予" else "未开启",
                detail =
                    if (snapshot.exactAlarmGranted) {
                        "已允许按准确时间触发本应用的定时提醒与倒计时。"
                    } else {
                        "Android 14+ 要求在系统「闹钟和提醒」页单独开启精确调度，返回后自动刷新状态。"
                    },
                actionLabel = if (snapshot.exactAlarmGranted) null else "开启闹钟与提醒权限",
                action =
                    if (snapshot.exactAlarmGranted) {
                        GrantPermissionActionKind.None
                    } else {
                        GrantPermissionActionKind.OpenSystemSettings(
                            SystemPermissionRequest(SystemPermissionDestination.EXACT_ALARM),
                        )
                    },
                fallbackGuidance =
                    if (snapshot.exactAlarmGranted) {
                        null
                    } else {
                        "替代方式：未开启精确闹钟时，私有提醒清单仍正常读写；闹钟与倒计时可在系统时钟手动设置。"
                    },
            ),
        )
    }

private fun evaluateHealthPermissions(
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    allowBackground: Boolean,
    snapshot: MobileGrantOsPermissionSnapshot,
): List<GrantPermissionItem> {
    when (snapshot.healthConnectAvailability) {
        HealthConnectAvailability.Unavailable ->
            return listOf(
                GrantPermissionItem(
                    id = "health.sdk",
                    title = "Health Connect 服务",
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel = if (snapshot.healthConnectLoadError != null) "读取失败" else "系统不可用",
                    detail = snapshot.healthConnectLoadError ?: "当前设备不支持 Health Connect，无法读写系统健康数据。",
                    actionLabel = null,
                    action = GrantPermissionActionKind.None,
                    fallbackGuidance = "替代方式：可直接在对话中手动告知步数、睡眠、体重或饮水等记录。",
                ),
            )
        HealthConnectAvailability.ProviderUpdateRequired ->
            return listOf(
                GrantPermissionItem(
                    id = "health.sdk",
                    title = "Health Connect 服务",
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel = "需要更新",
                    detail = snapshot.healthConnectLoadError ?: "当前设备的 Health Connect 需要更新后才能申请或读写健康权限。",
                    actionLabel = "打开 Health Connect",
                    action =
                        GrantPermissionActionKind.OpenSystemSettings(
                            SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                        ),
                    fallbackGuidance = "替代方式：更新前可直接在对话中手动提供健康数值。",
                ),
            )
        HealthConnectAvailability.Available -> Unit
    }

    return buildList {
        val wantRead = MobileOperationType.READ in selectedOperations
        val wantWrite = MobileOperationType.CREATE in selectedOperations
        val selectedRead = dataScope.healthReadMetrics.intersect(ANDROID_HEALTH_CONNECT_METRICS)
        val selectedWrite = dataScope.healthWriteMetrics.intersect(UPSTREAM_HEALTH_WRITE_METRICS)

        if (wantRead && selectedRead.isNotEmpty()) {
            val baselineRead = HealthConnectPermissionCatalog.missingReadPermissions(selectedRead, emptySet())
            val missingRead =
                if (snapshot.healthConnectPermissionsLoaded) {
                    HealthConnectPermissionCatalog.missingReadPermissions(
                        metrics = selectedRead,
                        grantedPermissions = snapshot.healthConnectGrantedPermissions,
                    )
                } else {
                    baselineRead
                }
            val totalRead = baselineRead.size.coerceAtLeast(missingRead.size)
            val grantedCount = (totalRead - missingRead.size).coerceAtLeast(0)
            val allGranted = snapshot.healthConnectPermissionsLoaded && missingRead.isEmpty() && baselineRead.isNotEmpty()
            val previouslyAsked = missingRead.isNotEmpty() && missingRead.all { it in snapshot.requestedPermissions }
            val state =
                when {
                    allGranted -> RuntimePermissionState.GRANTED
                    previouslyAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.read",
                    title = "Health Connect 读取权限（已选 ${selectedRead.size} 项指标）",
                    state = state,
                    statusLabel =
                        when {
                            !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null -> "读取失败"
                            !snapshot.healthConnectPermissionsLoaded -> "正在检查"
                            allGranted -> "已全部授予"
                            else -> "已授 $grantedCount / $totalRead 项许可"
                        },
                    detail =
                        when {
                            !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null ->
                                snapshot.healthConnectLoadError
                            allGranted -> "已勾选的健康读取指标均已获得 Health Connect 系统许可。"
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                "仍有 ${missingRead.size} 项读取许可未授予，请在 Health Connect 权限管理页手动开启后返回。"
                            else ->
                                "按需仅申请当前已勾选读取指标对应的 ${missingRead.size} 项 Health Connect 许可。"
                        },
                    actionLabel =
                        when {
                            allGranted -> null
                            state == RuntimePermissionState.PERMANENTLY_DENIED -> "前往 Health Connect 恢复"
                            else -> "申请所选健康读取权限"
                        },
                    action =
                        when {
                            allGranted -> GrantPermissionActionKind.None
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(missingRead)
                        },
                    fallbackGuidance =
                        if (allGranted) {
                            null
                        } else {
                            "替代方式：未授权的指标将不会返回，也可直接在对话中手动告知相关数据。"
                        },
                ),
            )
        }

        if (wantWrite && selectedWrite.isNotEmpty()) {
            val requiredWrite = HealthConnectPermissionCatalog.requiredWritePermissions(selectedWrite)
            val missingWrite =
                if (snapshot.healthConnectPermissionsLoaded) {
                    requiredWrite - snapshot.healthConnectGrantedPermissions
                } else {
                    requiredWrite
                }
            val grantedCount = requiredWrite.size - missingWrite.size
            val allGranted = snapshot.healthConnectPermissionsLoaded && missingWrite.isEmpty() && requiredWrite.isNotEmpty()
            val previouslyAsked = missingWrite.isNotEmpty() && missingWrite.all { it in snapshot.requestedPermissions }
            val state =
                when {
                    allGranted -> RuntimePermissionState.GRANTED
                    previouslyAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.write",
                    title = "Health Connect 写入权限（已选 ${selectedWrite.size} 项指标）",
                    state = state,
                    statusLabel =
                        when {
                            !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null -> "读取失败"
                            !snapshot.healthConnectPermissionsLoaded -> "正在检查"
                            allGranted -> "已全部授予"
                            else -> "已授 $grantedCount / ${requiredWrite.size} 项许可"
                        },
                    detail =
                        when {
                            !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null ->
                                snapshot.healthConnectLoadError
                            allGranted -> "已勾选的健康写入指标均已获得 Health Connect 写入许可（写入通常需应用在前台）。"
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                "仍有 ${missingWrite.size} 项写入许可未授予，请在 Health Connect 权限管理页手动开启后返回。"
                            else ->
                                "按需仅申请当前已勾选写入指标对应的 ${missingWrite.size} 项 Health Connect 写入许可。"
                        },
                    actionLabel =
                        when {
                            allGranted -> null
                            state == RuntimePermissionState.PERMANENTLY_DENIED -> "前往 Health Connect 恢复"
                            else -> "申请所选健康写入权限"
                        },
                    action =
                        when {
                            allGranted -> GrantPermissionActionKind.None
                            state == RuntimePermissionState.PERMANENTLY_DENIED ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(missingWrite)
                        },
                    fallbackGuidance =
                        if (allGranted) {
                            null
                        } else {
                            "替代方式：未开启写入时可仅保留健康读取，或在健康应用中手动记录。"
                        },
                ),
            )
        }

        if (allowBackground && wantRead) {
            val bgPerm = HealthConnectPermissionCatalog.backgroundReadPermission
            val bgGranted = snapshot.healthConnectPermissionsLoaded && bgPerm in snapshot.healthConnectGrantedPermissions
            val bgAsked = !bgGranted && bgPerm in snapshot.requestedPermissions
            val bgState =
                when {
                    bgGranted -> RuntimePermissionState.GRANTED
                    bgAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.background",
                    title = "Health Connect 后台读取权限",
                    state = bgState,
                    statusLabel =
                        when {
                            !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null -> "读取失败"
                            !snapshot.healthConnectPermissionsLoaded -> "正在检查"
                            bgGranted -> "已授予"
                            bgAsked -> "需在系统页开启"
                            else -> "未授予"
                        },
                    detail =
                        if (!snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null) {
                            snapshot.healthConnectLoadError
                        } else if (bgGranted) {
                            "已允许在后台按授权范围读取健康汇总（写入仍受系统前台限制）。"
                        } else {
                            "Android 14+ 后台读取健康数据需要 Health Connect 专用后台读取权限；未开启时后台请求将被系统拦截。"
                        },
                    actionLabel =
                        when {
                            bgGranted -> null
                            bgAsked -> "前往 Health Connect 开启"
                            else -> "申请后台健康读取权限"
                        },
                    action =
                        when {
                            bgGranted -> GrantPermissionActionKind.None
                            bgAsked ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(setOf(bgPerm))
                        },
                    fallbackGuidance =
                        if (bgGranted) {
                            null
                        } else {
                            "替代方式：关闭下方后台开关后，可在应用前台正常读取健康汇总。"
                        },
                ),
            )
        }

        if (wantRead) {
            val histPerm = HealthConnectPermissionCatalog.historyReadPermission
            val histGranted = snapshot.healthConnectPermissionsLoaded && histPerm in snapshot.healthConnectGrantedPermissions
            val histAsked = !histGranted && histPerm in snapshot.requestedPermissions
            val histState =
                when {
                    histGranted -> RuntimePermissionState.GRANTED
                    histAsked -> RuntimePermissionState.PERMANENTLY_DENIED
                    else -> RuntimePermissionState.NOT_REQUESTED
                }
            add(
                GrantPermissionItem(
                    id = "health.history",
                    title = "Health Connect 超过 30 天历史读取（可选）",
                    state = histState,
                    statusLabel =
                        when {
                            !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null -> "读取失败"
                            !snapshot.healthConnectPermissionsLoaded -> "正在检查"
                            histGranted -> "已授予"
                            else -> "未开启（仅限近 30 天）"
                        },
                    detail =
                        if (!snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null) {
                            snapshot.healthConnectLoadError
                        } else if (histGranted) {
                            "可按需查询超过 30 天的历史健康汇总数据。"
                        } else {
                            "Android 默认仅允许读取近 30 天健康数据；如需查询更早记录，可按需单项申请此权限。"
                        },
                    actionLabel =
                        when {
                            histGranted -> null
                            histAsked -> "前往 Health Connect 开启"
                            else -> "按需申请历史读取"
                        },
                    action =
                        when {
                            histGranted -> GrantPermissionActionKind.None
                            histAsked ->
                                GrantPermissionActionKind.OpenSystemSettings(
                                    SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                )
                            else -> GrantPermissionActionKind.RequestHealthConnectPermissions(setOf(histPerm))
                        },
                    requiredForSelectedConfig = false,
                ),
            )
        }

        val hasReadableGrant =
            HEALTH_ANDROID_SUPPORTED_METRICS.any {
                HealthConnectPermissionCatalog.hasReadPermissionForMetric(it, snapshot.healthConnectGrantedPermissions)
            }
        val sourceLabels = snapshot.localConnectedHealthSources.filter(String::isNotBlank)
        val connectedState =
            when {
                snapshot.healthConnectPermissionsLoaded &&
                    snapshot.localConnectedHealthSourcesLoaded &&
                    sourceLabels.isNotEmpty() -> RuntimePermissionState.GRANTED
                else -> RuntimePermissionState.NOT_REQUESTED
            }
        val connectedStatusLabel =
            when {
                !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null -> "读取失败"
                !snapshot.healthConnectPermissionsLoaded -> "正在检查"
                snapshot.localConnectedHealthSourcesError != null -> "读取失败"
                !snapshot.localConnectedHealthSourcesLoaded -> "正在检查"
                sourceLabels.isNotEmpty() -> "${sourceLabels.size} 个来源"
                !hasReadableGrant -> "未授权读取"
                else -> "暂无来源"
            }
        val connectedDetail =
            when {
                !snapshot.healthConnectPermissionsLoaded && snapshot.healthConnectLoadError != null ->
                    snapshot.healthConnectLoadError
                !snapshot.healthConnectPermissionsLoaded ->
                    "正在检查本机已授权指标近 30 天的数据来源（仅本机展示，不会发给 Bot）。"
                snapshot.localConnectedHealthSourcesError != null ->
                    snapshot.localConnectedHealthSourcesError
                !snapshot.localConnectedHealthSourcesLoaded ->
                    "正在读取本机已授权指标近 30 天的数据来源（仅本机展示，不会发给 Bot）。"
                sourceLabels.isNotEmpty() ->
                    "近 30 天本机来源：${sourceLabels.joinToString("、")}（仅本机展示，不会发给 Bot）。"
                !hasReadableGrant ->
                    "授予健康读取权限后，可在本机查看近 30 天的数据来源（仅本机展示，不会发给 Bot）。"
                else ->
                    "已授权指标近 30 天暂未检测到来源应用，可点击下方管理已连接应用（仅本机展示，不会发给 Bot）。"
            }
        add(
            GrantPermissionItem(
                id = "health.connected_apps",
                title = "已连接的健康应用",
                state = connectedState,
                statusLabel = connectedStatusLabel,
                detail = connectedDetail,
                actionLabel = "连接健康应用",
                action =
                    GrantPermissionActionKind.OpenSystemSettings(
                        SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS),
                    ),
                requiredForSelectedConfig = false,
            ),
        )
    }
}

private fun evaluateFilesPermissions(
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    snapshot: MobileGrantOsPermissionSnapshot,
    availableFolderRootsCount: Int,
    selectedFolderWritable: Boolean,
    nonWritableFolderLabels: List<String> = emptyList(),
): List<GrantPermissionItem> =
    when (dataScope.fileAccessTier) {
        FileAccessTier.ALL_FILES ->
            listOf(
                GrantPermissionItem(
                    id = "files.all_files",
                    title = "所有文件访问权限",
                    state =
                        if (snapshot.allFilesAccessGranted) {
                            RuntimePermissionState.GRANTED
                        } else {
                            RuntimePermissionState.DENIED_RETRYABLE
                        },
                    statusLabel = if (snapshot.allFilesAccessGranted) "已授予" else "未开启",
                    detail =
                        if (snapshot.allFilesAccessGranted) {
                            "系统已开启所有文件访问；远端文件桥仅访问已选共享文件夹，并遵循锁屏即停约束。"
                        } else {
                            "需在 Android 系统「所有文件访问」页手动开启，返回后将自动刷新状态。"
                        },
                    actionLabel = if (snapshot.allFilesAccessGranted) null else "前往所有文件权限",
                    action =
                        if (snapshot.allFilesAccessGranted) {
                            GrantPermissionActionKind.None
                        } else {
                            GrantPermissionActionKind.OpenSystemSettings(
                                SystemPermissionRequest(SystemPermissionDestination.ALL_FILES_ACCESS),
                            )
                        },
                    fallbackGuidance =
                        if (snapshot.allFilesAccessGranted) {
                            null
                        } else {
                            "替代方式：推荐使用「指定文件夹」，仅向此伙伴开放明确目录。"
                        },
                ),
            )
        FileAccessTier.SPECIFIC_FOLDERS -> {
            val wantsWrite =
                MobileOperationType.CREATE in selectedOperations ||
                    MobileOperationType.UPDATE in selectedOperations
            when {
                availableFolderRootsCount == 0 && dataScope.fileRoots.isEmpty() ->
                    listOf(
                        GrantPermissionItem(
                            id = "files.folders",
                            title = "指定共享文件夹",
                            state = RuntimePermissionState.NOT_REQUESTED,
                            statusLabel = "尚未选择文件夹",
                            detail = "点击下方按钮直接选择要共享给此 Bot 的文件夹，选择后自动加入授权范围。",
                            actionLabel = "选择共享文件夹",
                            action = GrantPermissionActionKind.PickSharedFolder,
                            fallbackGuidance = "替代方式：也可在对话附件面板中按次主动发送单个文件。",
                        ),
                    )
                wantsWrite && !selectedFolderWritable && dataScope.fileRoots.isNotEmpty() -> {
                    val detailText =
                        if (nonWritableFolderLabels.isNotEmpty()) {
                            val names = nonWritableFolderLabels.joinToString("、") { "「$it」" }
                            "以下共享文件夹当前没有写入权限：$names；如需新建或修改文件，请重新选择并授予写入权限。"
                        } else {
                            "当前共享文件夹只有只读权限；如需新建或修改文件，请重新选择并授予写入权限。"
                        }
                    listOf(
                        GrantPermissionItem(
                            id = "files.folders.write",
                            title = "文件夹写入权限",
                            state = RuntimePermissionState.DENIED_RETRYABLE,
                            statusLabel = "当前仅只读",
                            detail = detailText,
                            actionLabel = "重新选择并授予写入权限",
                            action = GrantPermissionActionKind.PickSharedFolder,
                            fallbackGuidance = "替代方式：保留只读权限，仅勾选「读取」或「执行」。",
                        ),
                    )
                }
                else -> emptyList()
            }
        }
        FileAccessTier.DENIED -> emptyList()
    }

internal fun summarizeCapabilityOsReadiness(
    capability: MobileCapability,
    grant: MobileCapabilityGrant?,
    snapshot: MobileGrantOsPermissionSnapshot,
    availableFolderRootsCount: Int = 0,
): String? {
    if (grant == null || grant.duration == MobileGrantDuration.DENY) return null
    val items =
        evaluateCapabilityPermissionItems(
            capability = capability,
            selectedOperations = grant.allowedOperations,
            dataScope = grant.dataScope,
            allowBackground = grant.allowBackground,
            snapshot = snapshot,
            availableFolderRootsCount = availableFolderRootsCount,
        ).filter { it.requiredForSelectedConfig }
    val unavailable = items.firstOrNull { it.state == RuntimePermissionState.UNAVAILABLE }
    if (unavailable != null) return unavailable.statusLabel
    val missing = items.filter { it.state != RuntimePermissionState.GRANTED }
    if (missing.isEmpty()) return null
    return when {
        missing.size == 1 -> "缺系统许可：${missing.first().title}"
        else -> "缺 ${missing.size} 项系统许可"
    }
}

private fun runtimeStatusLabel(state: RuntimePermissionState): String =
    when (state) {
        RuntimePermissionState.GRANTED -> "已授予"
        RuntimePermissionState.NOT_REQUESTED -> "未授予"
        RuntimePermissionState.DENIED_RETRYABLE -> "上次未允许"
        RuntimePermissionState.PERMANENTLY_DENIED -> "已永久拒绝"
        RuntimePermissionState.UNAVAILABLE -> "系统不可用"
    }

internal tailrec fun Context.findGrantHostActivityOrNull(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findGrantHostActivityOrNull()
        else -> null
    }

private fun readPromptHistory(context: Context): Set<String> =
    runCatching {
        context.applicationContext
            .getSharedPreferences(GRANT_PERMISSION_PROMPT_HISTORY_PREFS, Context.MODE_PRIVATE)
            .all
            .filterValues { it == true }
            .keys
            .toSet()
    }.getOrDefault(emptySet())

private fun recordPromptHistory(
    context: Context,
    addKeys: Collection<String> = emptyList(),
    clearKeys: Collection<String> = emptyList(),
) {
    if (addKeys.isEmpty() && clearKeys.isEmpty()) return
    runCatching {
        val editor =
            context.applicationContext
                .getSharedPreferences(GRANT_PERMISSION_PROMPT_HISTORY_PREFS, Context.MODE_PRIVATE)
                .edit()
        for (key in addKeys) editor.putBoolean(key, true)
        for (key in clearKeys) editor.remove(key)
        editor.apply()
    }
}

/** Only a returned permission result counts as an answer. A dismissed request can be empty. */
internal fun Context.recordMicrophoneResult(results: Map<String, Boolean>) {
    when (results[Manifest.permission.RECORD_AUDIO]) {
        true -> recordPromptHistory(this, clearKeys = listOf(Manifest.permission.RECORD_AUDIO))
        false -> recordPromptHistory(this, addKeys = listOf(Manifest.permission.RECORD_AUDIO))
        null -> Unit
    }
}

internal fun Context.microphonePermission(): RuntimePermissionState {
    val mic = Manifest.permission.RECORD_AUDIO
    val granted = checkSelfPermission(mic) == PackageManager.PERMISSION_GRANTED
    val requested = mic in readPromptHistory(this)
    if (granted && requested) recordPromptHistory(this, clearKeys = listOf(mic))
    return classifyRuntimePermissionState(
        granted = granted,
        shouldShowRationale = !granted && findGrantHostActivityOrNull()?.shouldShowRequestPermissionRationale(mic) == true,
        previouslyRequested = requested,
    )
}

internal fun readAndroidGrantOsPermissionSnapshot(
    context: Context,
    activity: Activity?,
    healthGrantedPermissions: Set<String> = emptySet(),
    healthPermissionsLoaded: Boolean = false,
    healthLoadError: String? = null,
    localConnectedHealthSources: List<String> = emptyList(),
    localConnectedHealthSourcesLoaded: Boolean = false,
    localConnectedHealthSourcesError: String? = null,
): MobileGrantOsPermissionSnapshot {
    val app = context.applicationContext

    fun hasPerm(permission: String): Boolean = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    val calendarRead = hasPerm(Manifest.permission.READ_CALENDAR)
    val calendarWrite = hasPerm(Manifest.permission.WRITE_CALENDAR)
    val contactsRead = hasPerm(Manifest.permission.READ_CONTACTS)
    val locationCoarse = hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)
    val locationFine = hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)
    val postNotif = hasPerm(Manifest.permission.POST_NOTIFICATIONS)
    val locationEnabled =
        runCatching {
            app.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        }.getOrDefault(false)
    val reminderChannelEnabled =
        runCatching {
            if (!postNotif) {
                false
            } else {
                val manager = app.getSystemService(NotificationManager::class.java)
                val existingChannel = manager?.getNotificationChannel(MOBILE_REMINDER_CHANNEL)
                if (existingChannel == null) {
                    manager?.areNotificationsEnabled() == true
                } else {
                    notificationAvailable(app, MOBILE_REMINDER_CHANNEL)
                }
            }
        }.getOrDefault(false)
    val exactAlarm =
        runCatching {
            app.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        }.getOrDefault(false)
    val allFiles =
        runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
    val accessibilityEnabled =
        runCatching { isScreenControlOsPermissionGranted() }.getOrDefault(false)
    val hcAvailability =
        runCatching {
            when (HealthConnectClient.getSdkStatus(app)) {
                HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.Available
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                    HealthConnectAvailability.ProviderUpdateRequired
                else -> HealthConnectAvailability.Unavailable
            }
        }.getOrDefault(HealthConnectAvailability.Unavailable)

    val trackedRuntime =
        listOf(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    val rationales =
        buildSet {
            if (activity != null) {
                for (perm in trackedRuntime) {
                    if (!hasPerm(perm) && runCatching { activity.shouldShowRequestPermissionRationale(perm) }.getOrDefault(false)) {
                        add(perm)
                    }
                }
            }
        }
    val grantedRuntime = trackedRuntime.filter(::hasPerm)
    val clearKeys =
        buildSet {
            addAll(grantedRuntime)
            if (healthPermissionsLoaded) addAll(healthGrantedPermissions)
        }
    val existingHistory = readPromptHistory(app)
    val toClear = existingHistory.intersect(clearKeys)
    if (toClear.isNotEmpty()) {
        recordPromptHistory(app, clearKeys = toClear)
    }
    val requestedHistory = existingHistory - toClear

    return MobileGrantOsPermissionSnapshot(
        calendarReadGranted = calendarRead,
        calendarWriteGranted = calendarWrite,
        contactsReadGranted = contactsRead,
        locationServiceEnabled = locationEnabled,
        locationCoarseGranted = locationCoarse,
        locationFineGranted = locationFine,
        postNotificationsGranted = postNotif,
        reminderChannelEnabled = reminderChannelEnabled,
        exactAlarmGranted = exactAlarm,
        allFilesAccessGranted = allFiles,
        accessibilityServiceEnabled = accessibilityEnabled,
        healthConnectAvailability = hcAvailability,
        healthConnectGrantedPermissions = healthGrantedPermissions,
        healthConnectPermissionsLoaded = healthPermissionsLoaded,
        healthConnectLoadError = healthLoadError,
        localConnectedHealthSources = localConnectedHealthSources,
        localConnectedHealthSourcesLoaded = localConnectedHealthSourcesLoaded,
        localConnectedHealthSourcesError = localConnectedHealthSourcesError,
        rationalePermissions = rationales,
        requestedPermissions = requestedHistory,
    )
}

/** Navigation has no result to display. Keep a failure only beside the action that failed. */
internal sealed interface GrantPermissionNotice {
    data class LaunchFailure(
        val item: GrantPermissionItem,
        val reason: String,
    ) : GrantPermissionNotice

    data class Folder(
        val message: String,
    ) : GrantPermissionNotice

    fun messageFor(
        items: List<GrantPermissionItem>,
        folderPickerVisible: Boolean = false,
    ): String? =
        when (this) {
            is LaunchFailure -> reason.takeIf { item in items }
            is Folder -> message.takeIf { folderPickerVisible || items.any { it.action == GrantPermissionActionKind.PickSharedFolder } }
        }
}

internal fun GrantPermissionItem.launchNotice(result: SystemPermissionLaunchResult): GrantPermissionNotice? =
    when (result) {
        is SystemPermissionLaunchResult.Launched -> null
        is SystemPermissionLaunchResult.Failed -> GrantPermissionNotice.LaunchFailure(this, result.reason)
    }

internal class MobileGrantPermissionController(
    val snapshot: MobileGrantOsPermissionSnapshot,
    val lastNotice: GrantPermissionNotice?,
    val dispatch: (GrantPermissionItem) -> Unit,
    val refresh: () -> Unit,
)

/**
 * Read-only on-mount and `ON_RESUME` OS permission observer with single-item, user-initiated
 * on-demand permission launchers. Never batch-prompts on startup and never auto-replays any action
 * when permissions are granted or restored.
 */
@Composable
internal fun rememberMobileGrantPermissionController(
    probeHealthConnect: Boolean,
    editor: Pair<MobileCapability, MobileCapabilityGrant?>?,
    snapshotOverride: MobileGrantOsPermissionSnapshot? = null,
    onActionOverride: ((GrantPermissionItem) -> Unit)? = null,
    folderOwner: String? = null,
    folderProfile: String? = null,
    folderSiteKey: String? = null,
    persistOnPick: Boolean = true,
    onFolderPicked: ((String) -> Unit)? = null,
): MobileGrantPermissionController {
    val context = LocalContext.current
    val activity = LocalActivity.current ?: context.findGrantHostActivityOrNull()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var refreshTick by remember { mutableIntStateOf(0) }
    var lastNotice by remember(folderOwner, folderProfile, folderSiteKey, editor) { mutableStateOf<GrantPermissionNotice?>(null) }
    var healthGranted by remember { mutableStateOf<Set<String>>(emptySet()) }
    var healthLoaded by remember { mutableStateOf(false) }
    var healthLoadError by remember { mutableStateOf<String?>(null) }
    var healthSources by remember { mutableStateOf<List<String>>(emptyList()) }
    var healthSourcesLoaded by remember { mutableStateOf(false) }
    var healthSourcesError by remember { mutableStateOf<String?>(null) }
    var pendingRuntimeRequested by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingHealthRequested by remember { mutableStateOf<Set<String>>(emptySet()) }

    val settingsLauncher = remember(context) { AndroidSystemPermissionLauncher(context) }

    val runtimeLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val asked = pendingRuntimeRequested.ifEmpty { results.keys.toList() }
            pendingRuntimeRequested = emptyList()
            val denied = asked.filter { perm -> results[perm] == false }
            val granted = asked.filter { perm -> results[perm] == true }
            recordPromptHistory(context, addKeys = denied, clearKeys = granted)
            refreshTick++
        }

    val folderPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            if (!isSafeSharedFolderTreeUri(context, uri)) {
                lastNotice = GrantPermissionNotice.Folder("不允许选择应用私有目录，请选择外部共享文件夹。")
                return@rememberLauncherForActivityResult
            }
            val account = DashboardSessions.get(context).account
            val owner = folderOwner ?: account?.storage?.identity
            val profile = folderProfile ?: account?.api?.nativeGateway?.currentProfile
            val siteKey =
                folderSiteKey ?: account
                    ?.api
                    ?.origin
                    ?.toString()
                    ?.removeSuffix("/")
            val label = formatSafFolderLabel(uri.toString())
            if (!persistOnPick) {
                val flagsReadWrite =
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                val writable =
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(uri, flagsReadWrite)
                        true
                    }.getOrElse {
                        runCatching {
                            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            false
                        }.getOrNull()
                    }
                if (writable == null) {
                    lastNotice = GrantPermissionNotice.Folder("无法持久化该文件夹权限，请重新选择。")
                } else {
                    val modeText = if (writable) "可读写" else "只读"
                    lastNotice = GrantPermissionNotice.Folder("已暂存文件夹「$label」（$modeText），保存授权后生效。")
                    onFolderPicked?.invoke(uri.toString())
                    refreshTick++
                }
            } else if (owner != null && profile != null && siteKey != null) {
                val manager = MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                val folders = PhoneFolders(context)
                val synced =
                    runCatching {
                        val added =
                            runCatching {
                                manager.grantFolder(
                                    owner = owner,
                                    profile = profile,
                                    treeUri = uri.toString(),
                                    label = label,
                                    writable = true,
                                    siteKey = siteKey,
                                    allowBatchWrites = false,
                                )
                            }.getOrElse {
                                manager.grantFolder(
                                    owner = owner,
                                    profile = profile,
                                    treeUri = uri.toString(),
                                    label = label,
                                    writable = false,
                                    siteKey = siteKey,
                                    allowBatchWrites = false,
                                )
                            }
                        val existing = folders.folder(owner, profile, siteKey)
                        if (existing == null || existing.uri == uri) {
                            folders.choose(owner, profile, uri, edit = added.writable, site = siteKey) { true }
                        }
                        added
                    }
                synced
                    .onSuccess { granted ->
                        runCatching { account?.api?.nativeGateway?.forgetPhoneAccess(profile) }
                        val modeText = if (granted.writable) "可读写" else "只读"
                        lastNotice = GrantPermissionNotice.Folder("已授权文件夹「${granted.label}」（$modeText）。")
                        onFolderPicked?.invoke(granted.treeUri)
                        refreshTick++
                    }.onFailure {
                        lastNotice = GrantPermissionNotice.Folder("无法持久化该文件夹权限，请重新选择。")
                    }
            } else {
                lastNotice = GrantPermissionNotice.Folder("已选择文件夹「$label」。")
                onFolderPicked?.invoke(uri.toString())
                refreshTick++
            }
        }

    val healthConnectLauncher =
        rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { grantedSet ->
            val asked = pendingHealthRequested
            pendingHealthRequested = emptySet()
            healthGranted = grantedSet
            healthLoaded = true
            healthLoadError = null
            healthSources = emptyList()
            healthSourcesLoaded = false
            healthSourcesError = null
            val missing = asked - grantedSet
            recordPromptHistory(context, addKeys = missing, clearKeys = grantedSet)
            refreshTick++
        }

    DisposableEffect(lifecycle, snapshotOverride) {
        if (snapshotOverride != null) return@DisposableEffect onDispose {}
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    refreshTick++
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(context, probeHealthConnect, refreshTick, snapshotOverride) {
        if (snapshotOverride != null || !probeHealthConnect) return@LaunchedEffect
        val app = context.applicationContext
        val probeState =
            withContext(Dispatchers.IO) {
                readHealthConnectUiState(
                    sdkStatusProvider = { HealthConnectClient.getSdkStatus(app) },
                    grantedPermissionsProvider = {
                        HealthConnectClient.getOrCreate(app).permissionController.getGrantedPermissions()
                    },
                    localSourcesProvider = {
                        readLocalConnectedHealthSources(AndroidHealthConnectBackend(app))
                    },
                    labelResolver = { pkg ->
                        runCatching {
                            val pm = app.packageManager
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        }.getOrNull()
                    },
                )
            }
        healthGranted = probeState.grantedPermissions
        healthLoaded = probeState.permissionsLoaded
        healthLoadError = probeState.loadError
        healthSources = probeState.localConnectedSources
        healthSourcesLoaded = probeState.localConnectedSourcesLoaded
        healthSourcesError = probeState.localConnectedSourcesError
    }

    val liveSnapshot =
        snapshotOverride
            ?: remember(
                context,
                activity,
                refreshTick,
                healthGranted,
                healthLoaded,
                healthLoadError,
                healthSources,
                healthSourcesLoaded,
                healthSourcesError,
            ) {
                readAndroidGrantOsPermissionSnapshot(
                    context = context,
                    activity = activity,
                    healthGrantedPermissions = healthGranted,
                    healthPermissionsLoaded = healthLoaded,
                    healthLoadError = healthLoadError,
                    localConnectedHealthSources = healthSources,
                    localConnectedHealthSourcesLoaded = healthSourcesLoaded,
                    localConnectedHealthSourcesError = healthSourcesError,
                )
            }

    fun launchLocationSettings(item: GrantPermissionItem) {
        val candidates =
            listOf(
                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        for (intent in candidates) {
            try {
                context.applicationContext.startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        lastNotice = GrantPermissionNotice.LaunchFailure(item, "设备未提供系统定位设置入口，请在手机系统设置中手动开启位置信息。")
    }

    val dispatch: (GrantPermissionItem) -> Unit = { item ->
        if (onActionOverride != null) {
            onActionOverride(item)
        } else {
            lastNotice = null
            when (val action = item.action) {
                GrantPermissionActionKind.None -> Unit
                is GrantPermissionActionKind.RequestRuntimePermissions -> {
                    if (action.permissions.isNotEmpty()) {
                        if (Manifest.permission.POST_NOTIFICATIONS in action.permissions) {
                            runCatching { MobileReminders(context).prepareChannel() }
                        }
                        pendingRuntimeRequested = action.permissions
                        try {
                            runtimeLauncher.launch(action.permissions.toTypedArray())
                        } catch (_: RuntimeException) {
                            pendingRuntimeRequested = emptyList()
                            val fallback =
                                settingsLauncher.launch(
                                    SystemPermissionRouter.planIntents(
                                        context.packageName,
                                        SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS),
                                    ),
                                )
                            lastNotice = item.launchNotice(fallback)
                        }
                    }
                }
                is GrantPermissionActionKind.RequestHealthConnectPermissions -> {
                    if (action.permissions.isNotEmpty()) {
                        pendingHealthRequested = action.permissions
                        try {
                            healthConnectLauncher.launch(action.permissions)
                        } catch (_: RuntimeException) {
                            pendingHealthRequested = emptySet()
                            val fallback =
                                settingsLauncher.launch(
                                    SystemPermissionRouter.planIntents(
                                        context.packageName,
                                        SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                                    ),
                                )
                            lastNotice = item.launchNotice(fallback)
                        }
                    }
                }
                is GrantPermissionActionKind.OpenSystemSettings -> {
                    if (action.request.destination == SystemPermissionDestination.NOTIFICATION_CHANNEL ||
                        action.request.destination == SystemPermissionDestination.APP_NOTIFICATIONS
                    ) {
                        runCatching { MobileReminders(context).prepareChannel() }
                    }
                    val plan = SystemPermissionRouter.planIntents(context.packageName, action.request)
                    lastNotice = item.launchNotice(settingsLauncher.launch(plan))
                }
                GrantPermissionActionKind.OpenLocationSettings -> launchLocationSettings(item)
                GrantPermissionActionKind.PickSharedFolder -> {
                    try {
                        folderPickerLauncher.launch(null)
                    } catch (_: RuntimeException) {
                        lastNotice = GrantPermissionNotice.Folder("无法打开系统文件夹选择器。")
                    }
                }
            }
        }
    }

    return MobileGrantPermissionController(
        snapshot = liveSnapshot,
        lastNotice = lastNotice,
        dispatch = dispatch,
        refresh = { refreshTick++ },
    )
}

@Composable
internal fun CapabilitySystemPermissionsSection(
    items: List<GrantPermissionItem>,
    onAction: (GrantPermissionItem) -> Unit,
    notice: String? = null,
) {
    if (items.isEmpty() && notice.isNullOrBlank()) return
    val scheme = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(14.dp)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (items.isNotEmpty()) Text("系统权限", style = MaterialTheme.typography.labelLarge)
        notice?.takeIf { it.isNotBlank() }?.let { msg ->
            Text(
                msg,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        for (item in items) {
            val containerColor =
                when (item.state) {
                    RuntimePermissionState.GRANTED -> scheme.surfaceContainer
                    RuntimePermissionState.UNAVAILABLE,
                    RuntimePermissionState.PERMANENTLY_DENIED,
                    -> scheme.errorContainer
                    RuntimePermissionState.NOT_REQUESTED,
                    RuntimePermissionState.DENIED_RETRYABLE,
                    -> scheme.secondaryContainer
                }
            val contentColor =
                when (item.state) {
                    RuntimePermissionState.GRANTED -> scheme.onSurfaceVariant
                    RuntimePermissionState.UNAVAILABLE,
                    RuntimePermissionState.PERMANENTLY_DENIED,
                    -> scheme.onErrorContainer
                    RuntimePermissionState.NOT_REQUESTED,
                    RuntimePermissionState.DENIED_RETRYABLE,
                    -> scheme.onSecondaryContainer
                }
            Surface(
                color = containerColor,
                shape = cardShape,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            item.title,
                            style = MaterialTheme.typography.labelLarge,
                            color = contentColor,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            item.statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor,
                        )
                    }
                    Text(
                        item.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor,
                    )
                    if (item.state == RuntimePermissionState.UNAVAILABLE) {
                        item.fallbackGuidance?.takeIf { it.isNotBlank() }?.let { fallback ->
                            Text(
                                fallback,
                                style = MaterialTheme.typography.bodySmall,
                                color = contentColor,
                            )
                        }
                    }
                    val label = item.actionLabel
                    if (label != null && item.action != GrantPermissionActionKind.None) {
                        HermesButton(
                            text = label,
                            onClick = { onAction(item) },
                            style = HermesButtonStyle.Tonal,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .semantics { contentDescription = "${item.title}：$label" },
                        )
                    }
                }
            }
        }
    }
}
