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
import android.content.res.Resources
import android.location.LocationManager
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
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
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    data object RefreshHealth : GrantPermissionActionKind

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
    val localHealthSources: LocalHealthSources? = null,
    val healthSourceRefresh: Int? = null,
    val healthSupport: HealthPermissionSupport = HealthPermissionSupport(),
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

internal data class HealthPermissionSupport(
    val unavailable: Set<String> = emptySet(),
    val unverified: Set<String> = emptySet(),
) {
    fun allows(permission: String): Boolean = permission !in unavailable && permission !in unverified

    fun readable(metric: String): Boolean = HealthConnectPermissionCatalog.requiredReadPermissions(listOf(metric)).all(::allows)

    fun writable(metric: String): Boolean = HealthConnectPermissionCatalog.requiredWritePermissions(listOf(metric)).all(::allows)
}

// Feature availability belongs to this Health Connect provider, not to a particular Android release or Bot.
@OptIn(ExperimentalMindfulnessSessionApi::class)
internal fun readHealthPermissionSupport(featureStatus: (Int) -> Int): HealthPermissionSupport {
    val unavailable = mutableSetOf<String>()
    val unverified = mutableSetOf<String>()

    fun checkFeature(
        feature: Int,
        permissions: Set<String>,
    ) {
        val status =
            try {
                featureStatus(feature)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        when (status) {
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE -> Unit
            HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE -> unavailable.addAll(permissions)
            else -> unverified.addAll(permissions)
        }
    }

    val catalog = HealthConnectPermissionCatalog
    checkFeature(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE, catalog.requiredReadPermissions(listOf("wrist_temperature")))
    val mindfulness = listOf("mindful_minutes")
    checkFeature(
        HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
        catalog.requiredReadPermissions(mindfulness) + catalog.requiredWritePermissions(mindfulness),
    )
    checkFeature(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND, setOf(catalog.backgroundReadPermission))
    checkFeature(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY, setOf(catalog.historyReadPermission))
    return HealthPermissionSupport(unavailable, unverified)
}

internal data class HealthConnectUiProbeState(
    val grantedPermissions: Set<String> = emptySet(),
    val permissionsLoaded: Boolean = false,
    val loadError: String? = null,
    val availability: HealthConnectAvailability = HealthConnectAvailability.Unavailable,
    val support: HealthPermissionSupport = HealthPermissionSupport(),
)

/** Checking overview readiness must not read any health records. */
internal suspend fun readHealthConnectUiState(
    sdkStatusProvider: () -> Int,
    featureStatus: (Int) -> Int = { -1 },
    grantedPermissionsProvider: suspend () -> Set<String>,
): HealthConnectUiProbeState {
    val availability =
        try {
            when (sdkStatusProvider()) {
                HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.Available
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthConnectAvailability.ProviderUpdateRequired
                else -> HealthConnectAvailability.Unavailable
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return HealthConnectUiProbeState(loadError = "无法检测 Health Connect 状态，请稍后重试或前往系统设置查看。")
        }
    if (availability != HealthConnectAvailability.Available) {
        return HealthConnectUiProbeState(permissionsLoaded = true, availability = availability)
    }
    return try {
        HealthConnectUiProbeState(
            grantedPermissions = grantedPermissionsProvider(),
            permissionsLoaded = true,
            availability = availability,
            support = readHealthPermissionSupport(featureStatus),
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HealthConnectUiProbeState(availability = availability, loadError = "读取 Health Connect 权限状态失败，请返回重试或前往 Health Connect 查看。")
    }
}

internal suspend fun probeHealthConnectState(context: Context): HealthConnectUiProbeState =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val client by lazy { HealthConnectClient.getOrCreate(app) }
        readHealthConnectUiState(
            sdkStatusProvider = { HealthConnectClient.getSdkStatus(app) },
            featureStatus = { client.features.getFeatureStatus(it) },
            grantedPermissionsProvider = { client.permissionController.getGrantedPermissions() },
        )
    }

internal data class LocalHealthSources(
    val metrics: Set<String>,
    val labels: List<String> = emptyList(),
    val failed: Boolean = false,
)

internal suspend fun readLocalHealthSources(
    readableMetrics: Set<String>,
    localSourcesProvider: suspend (Set<String>) -> List<String>,
    accessStillValid: suspend () -> Boolean = { true },
    labelResolver: (String) -> String? = { null },
): LocalHealthSources {
    if (readableMetrics.isEmpty()) return LocalHealthSources(emptySet())
    return try {
        val labels = formatLocalHealthSourceLabels(localSourcesProvider(readableMetrics), labelResolver)
        // Resolving application labels can itself take time. Recheck after the last lookup.
        check(accessStillValid())
        LocalHealthSources(readableMetrics, labels)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        LocalHealthSources(readableMetrics, failed = true)
    }
}

private fun MobileGrantOsPermissionSnapshot.readableMetrics(selected: Set<String>): Set<String> =
    selected.filterTo(mutableSetOf()) {
        it in ANDROID_HEALTH_CONNECT_METRICS &&
            healthSupport.readable(it) &&
            HealthConnectPermissionCatalog.hasReadPermissionForMetric(it, healthConnectGrantedPermissions)
    }

/** Only an open read editor may look up record sources. Keep these labels off the grant and wire. */
@Composable
internal fun rememberHealthSourceSnapshot(
    snapshot: MobileGrantOsPermissionSnapshot,
    selected: Set<String>,
): MobileGrantOsPermissionSnapshot {
    val revision = snapshot.healthSourceRefresh ?: return snapshot
    if (!snapshot.healthConnectPermissionsLoaded ||
        snapshot.healthConnectAvailability != HealthConnectAvailability.Available
    ) {
        return snapshot
    }
    val readable = snapshot.readableMetrics(selected)
    if (readable.isEmpty()) return snapshot
    val app = LocalContext.current.applicationContext
    var sources by remember(app, revision, selected, readable) { mutableStateOf<LocalHealthSources?>(null) }
    LaunchedEffect(app, revision, selected, readable) {
        sources =
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                val backend = AndroidHealthConnectBackend(app)
                readLocalHealthSources(
                    readableMetrics = readable,
                    localSourcesProvider = { metrics ->
                        readLocalConnectedHealthSources(backend, metrics, checkActive = job::ensureActive)
                    },
                    accessStillValid = {
                        job.ensureActive()
                        val current = backend.grantedPermissions()
                        val required = HealthConnectPermissionCatalog.requiredReadPermissions(readable)
                        required.all { it !in snapshot.healthConnectGrantedPermissions || it in current }
                    },
                    labelResolver = { pkg ->
                        runCatching {
                            val pm = app.packageManager
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        }.getOrNull()
                    },
                )
            }
    }
    return snapshot.copy(localHealthSources = sources)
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
        "wrist_temperature" -> "手腕皮肤温度"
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
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context? = null,
): List<GrantPermissionItem> =
    when (capability) {
        MobileCapability.CALENDAR -> evaluateCalendarPermissions(selectedOperations, snapshot, locale, context)
        MobileCapability.CONTACTS -> evaluateContactsPermissions(selectedOperations, snapshot)
        MobileCapability.LOCATION -> evaluateLocationPermissions(dataScope, snapshot)
        MobileCapability.REMINDERS -> evaluateRemindersPermissions(snapshot)
        MobileCapability.HEALTH -> evaluateHealthPermissions(selectedOperations, dataScope, allowBackground, snapshot, locale, context)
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
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context? = null,
): List<GrantPermissionItem> =
    buildList {
        val labels = if (context != null) locale.mobileGrantLabels(context) else locale.mobileGrantLabels
        val readState =
            classifyRuntimePermissionState(
                granted = snapshot.calendarReadGranted,
                shouldShowRationale = Manifest.permission.READ_CALENDAR in snapshot.rationalePermissions,
                previouslyRequested = Manifest.permission.READ_CALENDAR in snapshot.requestedPermissions,
            )
        add(
            GrantPermissionItem(
                id = "calendar.read",
                title = labels.calendarReadTitle,
                state = readState,
                statusLabel = runtimeStatusLabel(readState, locale, context),
                detail = labels.calendarReadDetail(readState),
                actionLabel = labels.calendarReadAction(readState),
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
                        labels.calendarReadFallback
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
                    title = labels.calendarWriteTitle,
                    state = writeState,
                    statusLabel = runtimeStatusLabel(writeState, locale, context),
                    detail = labels.calendarWriteDetail(writeState),
                    actionLabel = labels.calendarWriteAction(writeState),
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
                            labels.calendarWriteFallback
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

private fun Resources?.grantStr(
    @StringRes resId: Int,
    fallback: () -> String,
): String = this?.getString(resId) ?: fallback()

private fun Resources?.grantFmt(
    @StringRes resId: Int,
    vararg args: Any,
    fallback: () -> String,
): String = this?.getString(resId, *args) ?: fallback()

private fun Resources?.grantPlural(
    @PluralsRes resId: Int,
    count: Int,
    fallback: () -> String,
): String = this?.getQuantityString(resId, count, count) ?: fallback()

private fun MobileGrantOsPermissionSnapshot.healthCheckError(
    locale: HermesLocale,
    res: Resources? = null,
): String? {
    val failure = healthConnectLoadError ?: return null
    val sdk = healthConnectAvailability != HealthConnectAvailability.Available
    if (locale == HermesLocale.ZH_CN) return failure
    val resId = if (sdk) R.string.grants_health_check_sdk_error else R.string.grants_health_check_perms_error
    return res.grantStr(resId) {
        when (locale) {
            HermesLocale.AR ->
                if (sdk) {
                    "تعذّر التحقق من توفّر Health Connect. أعِد المحاولة."
                } else {
                    "تعذّرت قراءة أذونات Health Connect. أعِد المحاولة."
                }
            else ->
                if (sdk) {
                    "Could not check Health Connect availability. Try again."
                } else {
                    "Could not read Health Connect permissions. Try again."
                }
        }
    }
}

internal fun HermesLocale.healthText(
    zh: String,
    en: String,
    ar: String,
): String =
    when (this) {
        HermesLocale.ZH_CN -> zh
        HermesLocale.AR -> ar
        else -> en
    }

internal data class HealthBackgroundOption(
    val detail: String,
    val canEnable: Boolean = true,
) {
    // Null inherits the untouched grant. Keep it revocable, but don't transfer it to a new operation.
    fun choice(
        requested: Boolean?,
        originalScope: Boolean,
    ): Boolean? = if (!canEnable && (requested == true || !originalScope)) false else requested
}

internal fun healthBackgroundOption(
    operations: Set<MobileOperationType>,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    context: Context? = null,
): HealthBackgroundOption {
    val res = context?.forHermesLocale(locale)?.resources
    val text = locale::healthText
    val read = MobileOperationType.READ in operations
    val write = MobileOperationType.CREATE in operations
    val permission = HealthConnectPermissionCatalog.backgroundReadPermission
    val support = snapshot.healthSupport
    return when {
        !read && !write ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_choose_action) {
                    text("请先选择操作。", "Choose an action first.", "اختر إجراءً أولًا.")
                },
                canEnable = false,
            )
        snapshot.healthConnectLoadError != null ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_check_error) {
                    text("暂时无法核对健康权限。", "Could not check health access.", "تعذّر التحقق من أذونات الصحة.")
                },
            )
        !snapshot.healthConnectPermissionsLoaded &&
            (snapshot.healthSourceRefresh != null || snapshot.healthConnectAvailability == HealthConnectAvailability.Available) ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_checking) {
                    text("正在核对健康权限。", "Checking health access.", "جارٍ التحقق من أذونات الصحة.")
                },
            )
        snapshot.healthConnectAvailability != HealthConnectAvailability.Available ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_unavailable) {
                    text("Health Connect 暂不可用。", "Health Connect is unavailable.", "خدمة Health Connect غير متاحة حاليًا.")
                },
                canEnable = false,
            )
        !read ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_write_only) {
                    text("仅限写入已授权的指标。", "Applies only to metrics you can write.", "للبيانات المسموح بكتابتها فقط.")
                },
            )
        permission in support.unavailable ->
            if (write) {
                HealthBackgroundOption(
                    res.grantStr(R.string.grants_health_bg_write_and_fg_read) {
                        text(
                            "可在后台记录。读取仅限前台。",
                            "You can record data in the background. Reading requires the app to be open.",
                            "يمكن تسجيل البيانات في الخلفية. تتطلب القراءة فتح التطبيق.",
                        )
                    },
                )
            } else {
                HealthBackgroundOption(
                    res.grantStr(R.string.grants_health_bg_fg_read_only) {
                        text("本机只支持前台读取。", "Keep the app open to read on this device.", "أبقِ التطبيق مفتوحًا للقراءة على هذا الجهاز.")
                    },
                    canEnable = false,
                )
            }
        permission in support.unverified ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_unverified) {
                    text("尚未核实后台读取支持。", "Could not check background reading.", "تعذّر التحقق من دعم القراءة في الخلفية.")
                },
            )
        permission !in snapshot.healthConnectGrantedPermissions ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_needs_permission) {
                    text("后台读取还需单独授权。", "Background reading needs separate access.", "تتطلب القراءة في الخلفية إذنًا منفصلًا.")
                },
            )
        else ->
            HealthBackgroundOption(
                res.grantStr(R.string.grants_health_bg_permitted_only) {
                    text("仅限已授权的健康指标。", "Only permitted health metrics.", "للمقاييس الصحية المصرّح بها فقط.")
                },
            )
    }
}

private fun healthSourceItem(
    selected: Set<String>,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    res: Resources? = null,
): GrantPermissionItem {
    val text = locale::healthText

    val readable = snapshot.readableMetrics(selected)
    val sources = snapshot.localHealthSources?.takeIf { it.metrics == readable }
    val checking = res.grantStr(R.string.grants_health_status_checking) { text("正在检查", "Checking", "جارٍ التحقق") }
    val failed = res.grantStr(R.string.grants_health_status_check_failed) { text("读取失败", "Check failed", "تعذّر التحقق") }
    val retry =
        res.grantStr(R.string.grants_health_source_retry) {
            text(
                "请在 Health Connect 中核对权限，返回后会重新检查。",
                "Check access in Health Connect and return to refresh.",
                "راجع الأذونات في Health Connect ثم عُد للتحديث.",
            )
        }
    val partial = readable.size < selected.size
    val (status, detail) =
        when {
            snapshot.healthConnectLoadError != null ->
                failed to (snapshot.healthCheckError(locale, res) ?: retry)
            selected.isEmpty() ->
                res.grantStr(R.string.grants_health_source_no_metrics) {
                    text("未选择读取指标", "No metrics selected", "لم تُحدّد مقاييس")
                } to
                    res.grantStr(R.string.grants_health_source_no_metrics_detail) {
                        text(
                            "选择要读取的指标后，可查看近期记录来源。",
                            "Select metrics to see recent record sources.",
                            "حدّد المقاييس لعرض مصادر السجلات الأخيرة.",
                        )
                    }
            !snapshot.healthConnectPermissionsLoaded ->
                checking to
                    res.grantStr(R.string.grants_health_source_checking_read) {
                        text(
                            "正在核对所选指标的读取权限。",
                            "Checking read access for the selected metrics.",
                            "جارٍ التحقق من إذن قراءة المقاييس المحدّدة.",
                        )
                    }
            selected.none(snapshot.healthSupport::readable) ->
                res.grantStr(R.string.grants_health_source_cannot_read) {
                    text("暂不可读取", "Cannot read yet", "القراءة غير متاحة حاليًا")
                } to
                    res.grantStr(R.string.grants_health_source_check_support) {
                        text(
                            "请查看所选指标的设备支持状态。",
                            "Check device support for the selected metrics.",
                            "تحقّق من دعم الجهاز للمقاييس المحدّدة.",
                        )
                    }
            readable.isEmpty() ->
                res.grantStr(R.string.grants_health_source_no_read) {
                    text("未授权读取", "No read access", "لا يوجد إذن قراءة")
                } to
                    res.grantStr(R.string.grants_health_source_allow_read_first) {
                        text(
                            "请先授予所选指标的读取权限。",
                            "Allow read access to the selected metrics first.",
                            "امنح إذن قراءة المقاييس المحدّدة أولًا.",
                        )
                    }
            sources == null ->
                checking to
                    res.grantStr(R.string.grants_health_source_checking_records) {
                        text(
                            "正在检查所选指标近 30 天的记录。",
                            "Checking the last 30 days of selected records.",
                            "جارٍ التحقق من السجلات المحدّدة لآخر 30 يومًا.",
                        )
                    }
            sources.failed -> failed to retry
            else -> {
                val count = sources.labels.size
                val visible = "${readable.size}/${selected.size}"
                val status =
                    when {
                        partial ->
                            res.grantStr(R.string.grants_health_source_partial) {
                                text("部分可见", "Partial access", "وصول جزئي")
                            }
                        count == 0 ->
                            res.grantStr(R.string.grants_health_source_no_records) {
                                text("暂无记录", "No records", "لا توجد سجلات")
                            }
                        else ->
                            res.grantPlural(R.plurals.grants_health_sources_count, count) {
                                text("$count 个来源", if (count == 1) "1 source" else "$count sources", "عدد المصادر $count")
                            }
                    }
                val scope =
                    if (partial) {
                        res.grantFmt(R.string.grants_health_source_partial_scope, visible) {
                            text("仅 $visible 项指标可读。", "Read access for $visible metrics.", "يمكن قراءة \u2066$visible\u2069 من المقاييس.")
                        }
                    } else {
                        ""
                    }
                val records =
                    if (count == 0) {
                        res.grantStr(R.string.grants_health_source_no_records_detail) {
                            text(
                                "近 30 天未查到所选可读指标的记录。",
                                "No records found for these metrics in the last 30 days.",
                                "لم نجد سجلات لهذه المقاييس في آخر 30 يومًا.",
                            )
                        }
                    } else {
                        val sep = res.grantFmt(R.string.grants_list_pair, "", "") { text("、", ", ", "، ") }
                        val names =
                            sources.labels.joinToString(sep) { label ->
                                if (locale == HermesLocale.AR) "\u2068$label\u2069" else label
                            }
                        res.grantFmt(R.string.grants_health_source_records_detail, names) {
                            text(
                                "近 30 天 · $names。来源仅在本机显示，不会发给 Bot。",
                                "Last 30 days · $names. Source names stay on this phone.",
                                "آخر 30 يومًا · $names. تبقى أسماء المصادر على هذا الهاتف.",
                            )
                        }
                    }
                val combined =
                    if (scope.isEmpty()) {
                        records
                    } else {
                        res.grantFmt(R.string.grants_health_source_scope_join, scope, records) {
                            if (locale == HermesLocale.ZH_CN) "$scope$records" else "$scope $records"
                        }
                    }
                status to combined
            }
        }
    val hasSources =
        !partial &&
            selected.isNotEmpty() &&
            snapshot.healthConnectPermissionsLoaded &&
            snapshot.healthConnectLoadError == null &&
            sources != null &&
            !sources.failed &&
            sources.labels.isNotEmpty()
    return GrantPermissionItem(
        id = "health.connected_apps",
        title = res.grantStr(R.string.grants_health_source_title) { text("健康记录来源", "Health record sources", "مصادر السجلات الصحية") },
        state = if (hasSources) RuntimePermissionState.GRANTED else RuntimePermissionState.NOT_REQUESTED,
        statusLabel = status,
        detail = detail,
        actionLabel = res.grantStr(R.string.grants_health_source_action) { text("连接健康应用", "Connect health apps", "ربط تطبيقات الصحة") },
        action =
            GrantPermissionActionKind.OpenSystemSettings(
                SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS),
            ),
        requiredForSelectedConfig = false,
    )
}

private fun healthSupportItems(
    requested: Set<String>,
    optional: Set<String>,
    support: HealthPermissionSupport,
    locale: HermesLocale,
    res: Resources? = null,
): List<GrantPermissionItem> =
    buildList {
        val text = locale::healthText
        val sep = res.grantFmt(R.string.grants_list_pair, "", "") { text("、", ", ", "، ") }
        val all = requested + optional
        for (pending in listOf(false, true)) {
            val affected = all.intersect(if (pending) support.unverified else support.unavailable)
            if (affected.isEmpty()) continue
            val labels =
                FirstLaunchPermissionsCatalog.healthConnectEntries
                    .filter { it.permissionName in affected }
                    .joinToString(sep) { locale.isolateTitle(it.labelFor(locale)) }
            val partial = requested.any(support::allows)
            add(
                GrantPermissionItem(
                    id = if (pending) "health.unverified" else "health.unavailable",
                    title = labels,
                    state = if (pending) RuntimePermissionState.NOT_REQUESTED else RuntimePermissionState.UNAVAILABLE,
                    statusLabel =
                        when {
                            pending ->
                                res.grantStr(R.string.grants_health_support_unverified_status) {
                                    text("待核实", "Not checked", "لم يُتحقق بعد")
                                }
                            partial ->
                                res.grantStr(R.string.grants_health_support_partial_status) {
                                    text("部分不可用", "Partly unavailable", "غير متاح جزئيًا")
                                }
                            else ->
                                res.grantStr(R.string.grants_health_support_unavailable_status) {
                                    text("设备未提供", "Unavailable", "غير متاح")
                                }
                        },
                    detail =
                        if (pending) {
                            res.grantStr(R.string.grants_health_support_unverified_detail) {
                                text(
                                    "暂时无法核实这台设备是否支持这些项目。",
                                    "Could not check whether this device supports these items.",
                                    "تعذّر التحقق من دعم هذا الجهاز لهذه العناصر.",
                                )
                            }
                        } else {
                            res.grantStr(R.string.grants_health_support_unavailable_detail) {
                                text(
                                    "当前设备上的 Health Connect 不提供这些项目。已保留选择，无需重复授权。",
                                    "Health Connect does not offer these items on this device. Your selection is unchanged.",
                                    "هذه العناصر غير متاحة في Health Connect على هذا الجهاز. لم تتغيّر اختياراتك.",
                                )
                            }
                        },
                    actionLabel =
                        if (!pending) {
                            null
                        } else {
                            res.grantStr(R.string.grants_health_action_check_again) {
                                text("重新检查", "Check again", "إعادة التحقق")
                            }
                        },
                    action = if (pending) GrantPermissionActionKind.RefreshHealth else GrantPermissionActionKind.None,
                    requiredForSelectedConfig = affected.any { it in requested },
                ),
            )
        }
    }

private fun evaluateHealthPermissions(
    selectedOperations: Set<MobileOperationType>,
    dataScope: MobileDataScope,
    allowBackground: Boolean,
    snapshot: MobileGrantOsPermissionSnapshot,
    locale: HermesLocale,
    context: Context? = null,
): List<GrantPermissionItem> {
    val res = context?.forHermesLocale(locale)?.resources
    val text = locale::healthText
    val failed = res.grantStr(R.string.grants_health_status_check_failed) { text("读取失败", "Check failed", "تعذّر التحقق") }
    // A live probe starts with no provider status. Never turn that initial state into an unsupported-device warning.
    val awaitingProbe = snapshot.healthSourceRefresh != null && !snapshot.healthConnectPermissionsLoaded
    when {
        !awaitingProbe && snapshot.healthConnectAvailability == HealthConnectAvailability.Unavailable ->
            return listOf(
                GrantPermissionItem(
                    id = "health.sdk",
                    title =
                        res.grantStr(R.string.grants_health_sdk_title) {
                            text("Health Connect 服务", "Health Connect", "Health Connect")
                        },
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel =
                        if (snapshot.healthConnectLoadError != null) {
                            failed
                        } else {
                            res.grantStr(R.string.grants_health_sdk_unavailable_status) {
                                text("系统不可用", "Unavailable", "غير متاح")
                            }
                        },
                    detail =
                        snapshot.healthCheckError(locale, res)
                            ?: res.grantStr(R.string.grants_health_sdk_unavailable_detail) {
                                text(
                                    "当前设备不支持 Health Connect，无法读写系统健康数据。",
                                    "Health Connect isn’t available on this device.",
                                    "خدمة Health Connect غير متاحة على هذا الجهاز.",
                                )
                            },
                    actionLabel = null,
                    action = GrantPermissionActionKind.None,
                    fallbackGuidance =
                        res.grantStr(R.string.grants_health_sdk_unavailable_fallback) {
                            text(
                                "也可在对话中手动提供健康记录。",
                                "You can also enter records in the chat.",
                                "يمكنك أيضًا إدخال سجلاتك في المحادثة.",
                            )
                        },
                ),
            )
        !awaitingProbe && snapshot.healthConnectAvailability == HealthConnectAvailability.ProviderUpdateRequired ->
            return listOf(
                GrantPermissionItem(
                    id = "health.sdk",
                    title =
                        res.grantStr(R.string.grants_health_sdk_title) {
                            text("Health Connect 服务", "Health Connect", "Health Connect")
                        },
                    state = RuntimePermissionState.UNAVAILABLE,
                    statusLabel =
                        res.grantStr(R.string.grants_health_sdk_update_status) {
                            text("需要更新", "Update needed", "يلزم التحديث")
                        },
                    detail =
                        snapshot.healthCheckError(locale, res)
                            ?: res.grantStr(R.string.grants_health_sdk_update_detail) {
                                text(
                                    "请先更新 Health Connect，再申请健康权限。",
                                    "Update Health Connect before requesting access.",
                                    "حدّث Health Connect قبل طلب الأذونات.",
                                )
                            },
                    actionLabel =
                        res.grantStr(R.string.grants_health_sdk_update_action) {
                            text("打开 Health Connect", "Open Health Connect", "فتح Health Connect")
                        },
                    action =
                        GrantPermissionActionKind.OpenSystemSettings(
                            SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
                        ),
                    fallbackGuidance =
                        res.grantStr(R.string.grants_health_sdk_update_fallback) {
                            text(
                                "更新前也可在对话中手动提供健康记录。",
                                "Until then, you can enter records in the chat.",
                                "يمكنك إدخال سجلاتك في المحادثة إلى حين التحديث.",
                            )
                        },
                ),
            )
    }

    return buildList {
        val wantRead = MobileOperationType.READ in selectedOperations
        val wantWrite = MobileOperationType.CREATE in selectedOperations
        val read = dataScope.healthReadMetrics.intersect(ANDROID_HEALTH_CONNECT_METRICS)
        val write = dataScope.healthWriteMetrics.intersect(UPSTREAM_HEALTH_WRITE_METRICS)
        if (!snapshot.healthConnectPermissionsLoaded) {
            val error = snapshot.healthCheckError(locale, res)
            add(
                GrantPermissionItem(
                    id = if (wantRead) "health.read" else "health.write",
                    title = "Health Connect",
                    state = RuntimePermissionState.NOT_REQUESTED,
                    statusLabel =
                        if (error == null) {
                            res.grantStr(R.string.grants_health_status_checking) { text("正在检查", "Checking", "جارٍ التحقق") }
                        } else {
                            failed
                        },
                    detail =
                        error
                            ?: res.grantStr(R.string.grants_health_checking_detail) {
                                text(
                                    "正在核对设备支持的健康指标和已授权项目。",
                                    "Checking supported metrics and permissions.",
                                    "جارٍ التحقق من المقاييس المدعومة والأذونات الممنوحة.",
                                )
                            },
                    actionLabel =
                        if (error == null) {
                            null
                        } else {
                            res.grantStr(R.string.grants_health_action_check_again) {
                                text("重新检查", "Check again", "إعادة التحقق")
                            }
                        },
                    action = if (error == null) GrantPermissionActionKind.None else GrantPermissionActionKind.RefreshHealth,
                ),
            )
            add(healthSourceItem(if (wantRead) read else emptySet(), snapshot, locale, res))
            return@buildList
        }
        val support = snapshot.healthSupport
        val selectedRead = read.filterTo(mutableSetOf(), support::readable)
        val selectedWrite = write.filterTo(mutableSetOf(), support::writable)
        val requested =
            buildSet {
                if (wantRead) addAll(HealthConnectPermissionCatalog.requiredReadPermissions(read))
                if (wantWrite) addAll(HealthConnectPermissionCatalog.requiredWritePermissions(write))
                if (wantRead && allowBackground) add(HealthConnectPermissionCatalog.backgroundReadPermission)
            }
        val optional = if (wantRead) setOf(HealthConnectPermissionCatalog.historyReadPermission) else emptySet()

        if (wantRead && selectedRead.isNotEmpty()) {
            val baselineRead = HealthConnectPermissionCatalog.missingReadPermissions(selectedRead, emptySet())
            val missingRead = HealthConnectPermissionCatalog.missingReadPermissions(selectedRead, snapshot.healthConnectGrantedPermissions)
            val totalRead = baselineRead.size.coerceAtLeast(missingRead.size)
            val grantedCount = (totalRead - missingRead.size).coerceAtLeast(0)
            val allGranted = missingRead.isEmpty() && baselineRead.isNotEmpty()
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
                    title = "Health Connect 读取权限（所选可用指标 ${selectedRead.size} 项）",
                    state = state,
                    statusLabel =
                        when {
                            allGranted && selectedRead.size < read.size -> "可用项已授权"
                            allGranted -> "已全部授予"
                            else -> "已授 $grantedCount / $totalRead 项许可"
                        },
                    detail =
                        when {
                            allGranted -> "所选且设备支持的健康读取指标均已获得 Health Connect 系统许可。"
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
            val missingWrite = requiredWrite - snapshot.healthConnectGrantedPermissions
            val grantedCount = requiredWrite.size - missingWrite.size
            val allGranted = missingWrite.isEmpty() && requiredWrite.isNotEmpty()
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
                    title = "Health Connect 写入权限（所选可用指标 ${selectedWrite.size} 项）",
                    state = state,
                    statusLabel =
                        when {
                            allGranted && selectedWrite.size < write.size -> "可用项已授权"
                            allGranted -> "已全部授予"
                            else -> "已授 $grantedCount / ${requiredWrite.size} 项许可"
                        },
                    detail =
                        when {
                            allGranted -> "所选且设备支持的健康写入指标均已获得 Health Connect 写入许可（写入通常需应用在前台）。"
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

        if (allowBackground && wantRead && support.allows(HealthConnectPermissionCatalog.backgroundReadPermission)) {
            val bgPerm = HealthConnectPermissionCatalog.backgroundReadPermission
            val bgGranted = bgPerm in snapshot.healthConnectGrantedPermissions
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
                    title =
                        res.grantStr(R.string.grants_health_bg_title) {
                            text("Health Connect 后台读取权限", "Health Connect background reads", "القراءة في الخلفية من Health Connect")
                        },
                    state = bgState,
                    statusLabel =
                        when {
                            bgGranted ->
                                res.grantStr(R.string.grants_health_bg_status_allowed) {
                                    text("已授予", "Allowed", "مسموح")
                                }
                            bgAsked ->
                                res.grantStr(R.string.grants_health_bg_status_settings) {
                                    text("需在系统页开启", "Allow in settings", "اسمح من الإعدادات")
                                }
                            else ->
                                res.grantStr(R.string.grants_health_bg_status_denied) {
                                    text("未授予", "Not allowed", "غير مسموح")
                                }
                        },
                    detail =
                        if (bgGranted) {
                            res.grantStr(R.string.grants_health_bg_detail_allowed) {
                                text("仅可读取已授权的指标。", "Only permitted metrics can be read.", "يمكن قراءة المقاييس المصرّح بها فقط.")
                            }
                        } else {
                            res.grantStr(R.string.grants_health_bg_detail_denied) {
                                text(
                                    "授权后才能在后台读取健康汇总。",
                                    "Allow access to read health summaries in the background.",
                                    "امنح الإذن لقراءة الملخصات الصحية في الخلفية.",
                                )
                            }
                        },
                    actionLabel =
                        when {
                            bgGranted -> null
                            bgAsked ->
                                res.grantStr(R.string.grants_health_bg_action_settings) {
                                    text("前往 Health Connect 开启", "Open Health Connect", "فتح Health Connect")
                                }
                            else ->
                                res.grantStr(R.string.grants_health_bg_action_request) {
                                    text("申请后台健康读取权限", "Allow background reads", "السماح بالقراءة في الخلفية")
                                }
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
                            res.grantStr(R.string.grants_health_bg_fallback) {
                                text(
                                    "也可在应用前台读取已授权的指标。",
                                    "You can still read permitted metrics with the app open.",
                                    "يمكنك قراءة المقاييس المصرّح بها عند فتح التطبيق.",
                                )
                            }
                        },
                ),
            )
        }

        if (wantRead && support.allows(HealthConnectPermissionCatalog.historyReadPermission)) {
            val histPerm = HealthConnectPermissionCatalog.historyReadPermission
            val histGranted = histPerm in snapshot.healthConnectGrantedPermissions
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
                            histGranted -> "已授予"
                            else -> "未开启（仅限近 30 天）"
                        },
                    detail =
                        if (histGranted) {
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

        addAll(healthSupportItems(requested, optional, support, locale, res))
        add(healthSourceItem(if (wantRead) read else emptySet(), snapshot, locale, res))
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
    if (capability == MobileCapability.HEALTH) {
        items.firstOrNull { it.action == GrantPermissionActionKind.RefreshHealth }?.let { return it.statusLabel }
    }
    val unavailable = items.firstOrNull { it.state == RuntimePermissionState.UNAVAILABLE }
    if (unavailable != null) return unavailable.statusLabel
    val missing = items.filter { it.state != RuntimePermissionState.GRANTED }
    if (missing.isEmpty()) return null
    return when {
        missing.size == 1 -> "缺系统许可：${missing.first().title}"
        else -> "缺 ${missing.size} 项系统许可"
    }
}

private fun runtimeStatusLabel(
    state: RuntimePermissionState,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context? = null,
): String {
    val labels = if (context != null) locale.mobileGrantLabels(context) else locale.mobileGrantLabels
    return labels.runtimeStatus(state)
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
    health: HealthConnectUiProbeState = HealthConnectUiProbeState(),
    healthSourceRefresh: Int? = null,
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
            if (health.permissionsLoaded) addAll(health.grantedPermissions)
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
        healthConnectAvailability = health.availability,
        healthConnectGrantedPermissions = health.grantedPermissions,
        healthConnectPermissionsLoaded = health.permissionsLoaded,
        healthConnectLoadError = health.loadError,
        healthSupport = health.support,
        healthSourceRefresh = healthSourceRefresh,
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
    val locale = LocalHermesLocale.current
    val localizedRes = remember(context, locale) { context.forHermesLocale(locale).resources }
    val activity = LocalActivity.current ?: context.findGrantHostActivityOrNull()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var refreshTick by remember { mutableIntStateOf(0) }
    var lastNotice by remember(folderOwner, folderProfile, folderSiteKey, editor) { mutableStateOf<GrantPermissionNotice?>(null) }
    var health by remember(context, probeHealthConnect, refreshTick, snapshotOverride) { mutableStateOf(HealthConnectUiProbeState()) }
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
                lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_private_rejected))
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
                    lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_persist_failed))
                } else {
                    val modeText =
                        localizedRes.getString(
                            if (writable) R.string.grants_folder_mode_read_write else R.string.grants_folder_mode_read_only,
                        )
                    lastNotice =
                        GrantPermissionNotice.Folder(
                            localizedRes.getString(R.string.grants_folder_staged, label, modeText),
                        )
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
                        val modeText =
                            localizedRes.getString(
                                if (granted.writable) R.string.grants_folder_mode_read_write else R.string.grants_folder_mode_read_only,
                            )
                        lastNotice =
                            GrantPermissionNotice.Folder(
                                localizedRes.getString(R.string.grants_folder_granted, granted.label, modeText),
                            )
                        onFolderPicked?.invoke(granted.treeUri)
                        refreshTick++
                    }.onFailure {
                        lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_persist_failed))
                    }
            } else {
                lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_selected, label))
                onFolderPicked?.invoke(uri.toString())
                refreshTick++
            }
        }

    val healthConnectLauncher =
        rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { grantedSet ->
            val asked = pendingHealthRequested
            pendingHealthRequested = emptySet()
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
        health = probeHealthConnectState(context)
    }

    val liveSnapshot =
        snapshotOverride
            ?: remember(context, activity, refreshTick, health) {
                readAndroidGrantOsPermissionSnapshot(
                    context = context,
                    activity = activity,
                    health = health,
                    healthSourceRefresh = refreshTick.takeIf { probeHealthConnect },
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
        lastNotice =
            GrantPermissionNotice.LaunchFailure(
                item,
                localizedRes.getString(R.string.grants_location_settings_unavailable),
            )
    }

    val dispatch: (GrantPermissionItem) -> Unit = { item ->
        if (onActionOverride != null) {
            onActionOverride(item)
        } else {
            lastNotice = null
            when (val action = item.action) {
                GrantPermissionActionKind.None -> Unit
                GrantPermissionActionKind.RefreshHealth -> refreshTick++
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
                        lastNotice = GrantPermissionNotice.Folder(localizedRes.getString(R.string.grants_folder_picker_unavailable))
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
    val activeLocale = LocalHermesLocale.current
    val localizedRes = LocalContext.current.forHermesLocale(activeLocale).resources
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (items.isNotEmpty()) {
            Text(
                localizedRes.getString(R.string.grants_system_permissions_heading),
                style = MaterialTheme.typography.labelLarge,
            )
        }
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
                                    .semantics {
                                        contentDescription = localizedRes.getString(R.string.grants_action_cd, item.title, label)
                                    },
                        )
                    }
                }
            }
        }
    }
}
