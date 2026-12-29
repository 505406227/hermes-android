package app.hermes.android

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Direct Android 14+ OS permission and system settings destinations.
 * Every OS-mandated page targets the exact direct subpage first, falling back to App Details ONLY
 * when the device genuinely lacks an activity for that subpage.
 */
internal enum class SystemPermissionDestination(
    val titleZh: String,
    val summaryZh: String,
) {
    ACCESSIBILITY("无障碍服务", "用于屏幕辅助读取与授权范围内的手机交互"),
    OVERLAY("悬浮窗权限", "用于在聊天外部展示会话气泡与实时悬浮窗"),
    EXACT_ALARM("闹钟与提醒", "用于按准确时间触发本地提醒与倒计时"),
    ALL_FILES_ACCESS("所有文件访问", "用于访问用户明确授权的共享存储目录与文件"),
    UNKNOWN_APP_SOURCES("安装未知应用", "用于安装已校验签名的官方客户端更新包"),
    NOTIFICATION_CHANNEL("通知渠道设置", "用于开启或调整指定通知渠道的提醒状态"),
    APP_NOTIFICATIONS("应用通知设置", "用于允许 Hermes 发送任务完成与审批通知"),
    TTS_SETTINGS("文字转语音引擎", "用于配置系统语音合成引擎、语言包和默认语速"),
    HEALTH_CONNECT_PERMISSIONS("Health Connect 健康权限", "用于管理步数、睡眠、运动等健康数据读写范围"),
    HEALTH_CONNECT_CONNECTED_APPS("Health Connect 已连接应用", "用于查看和管理已接入 Health Connect 的应用及数据权限"),
    APP_DETAILS("应用系统详情", "仅在系统无直达子页时用于检查运行时权限"),
}

internal enum class SystemPermissionStatus {
    GRANTED,
    DENIED,
    UNAVAILABLE_ON_DEVICE,
    MANUAL_VERIFICATION_ONLY,
}

@Immutable
internal data class SystemPermissionRequest(
    val destination: SystemPermissionDestination,
    val channelId: String? = null,
    val accessibilityComponent: String? = null,
    val rationaleZh: String = destination.summaryZh,
)

/**
 * Pure, framework-independent specification of an Android settings [Intent] candidate so exact
 * actions, package URIs, extras, and fallback ordering are deterministically testable on JVM.
 */
@Immutable
internal data class SystemIntentSpec(
    val action: String,
    val dataUri: String? = null,
    val stringExtras: Map<String, String> = emptyMap(),
    val isAppDetailsFallback: Boolean = false,
)

@Immutable
internal data class SystemPermissionIntentPlan(
    val destination: SystemPermissionDestination,
    val candidates: List<SystemIntentSpec>,
) {
    val primary: SystemIntentSpec
        get() = candidates.first()
}

internal sealed interface SystemPermissionLaunchResult {
    data class Launched(
        val destination: SystemPermissionDestination,
        val matchedSpec: SystemIntentSpec,
        val usedFallback: Boolean,
    ) : SystemPermissionLaunchResult

    data class Failed(
        val destination: SystemPermissionDestination,
        val reason: String,
    ) : SystemPermissionLaunchResult
}

internal sealed interface SystemPermissionReturnOutcome {
    val destination: SystemPermissionDestination

    data class GrantedNow(
        override val destination: SystemPermissionDestination,
    ) : SystemPermissionReturnOutcome

    data class StillDenied(
        override val destination: SystemPermissionDestination,
    ) : SystemPermissionReturnOutcome

    data class RevokedNow(
        override val destination: SystemPermissionDestination,
    ) : SystemPermissionReturnOutcome

    data class UnchangedGranted(
        override val destination: SystemPermissionDestination,
    ) : SystemPermissionReturnOutcome

    data class CompletedReturn(
        override val destination: SystemPermissionDestination,
        val status: SystemPermissionStatus,
    ) : SystemPermissionReturnOutcome
}

@Immutable
internal data class PendingSystemPermissionReturn(
    val request: SystemPermissionRequest,
    val statusBeforeLaunch: SystemPermissionStatus,
    val launchedAtMs: Long,
    val generation: Long,
)

internal interface SystemPermissionProbe {
    fun check(request: SystemPermissionRequest): SystemPermissionStatus
}

internal interface SystemPermissionLauncher {
    fun launch(plan: SystemPermissionIntentPlan): SystemPermissionLaunchResult
}

/**
 * Builds deterministic Android 14+ direct settings intent plans for every destination.
 */
internal object SystemPermissionRouter {
    internal const val ACTION_TTS_SETTINGS = "com.android.settings.TTS_SETTINGS"
    internal const val ACTION_MANAGE_HEALTH_PERMISSIONS =
        "android.health.connect.action.MANAGE_HEALTH_PERMISSIONS"
    internal const val ACTION_MANAGE_HEALTH_DATA =
        "android.health.connect.action.MANAGE_HEALTH_DATA"
    internal const val EXTRA_ACCESSIBILITY_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"

    fun planIntents(
        packageName: String,
        request: SystemPermissionRequest,
    ): SystemPermissionIntentPlan {
        val safePackage = packageName.trim()
        val pkgUri = "package:$safePackage"
        val appDetailsSpec =
            SystemIntentSpec(
                action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                dataUri = pkgUri,
                isAppDetailsFallback = true,
            )

        val candidates: List<SystemIntentSpec> =
            when (request.destination) {
                SystemPermissionDestination.ACCESSIBILITY ->
                    listOf(
                        SystemIntentSpec(
                            action = Settings.ACTION_ACCESSIBILITY_SETTINGS,
                            stringExtras =
                                request.accessibilityComponent
                                    ?.takeIf(String::isNotBlank)
                                    ?.let { mapOf(EXTRA_ACCESSIBILITY_FRAGMENT_ARG_KEY to it) }
                                    .orEmpty(),
                        ),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.OVERLAY ->
                    listOf(
                        SystemIntentSpec(
                            action = Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            dataUri = pkgUri,
                        ),
                        SystemIntentSpec(action = Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.EXACT_ALARM ->
                    listOf(
                        SystemIntentSpec(
                            action = Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            dataUri = pkgUri,
                        ),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.ALL_FILES_ACCESS ->
                    listOf(
                        SystemIntentSpec(
                            action = Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            dataUri = pkgUri,
                        ),
                        SystemIntentSpec(action = Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.UNKNOWN_APP_SOURCES ->
                    listOf(
                        SystemIntentSpec(
                            action = Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            dataUri = pkgUri,
                        ),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.NOTIFICATION_CHANNEL -> {
                    val channelId = request.channelId?.trim().orEmpty()
                    buildList {
                        if (channelId.isNotEmpty()) {
                            add(
                                SystemIntentSpec(
                                    action = Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
                                    stringExtras =
                                        mapOf(
                                            Settings.EXTRA_APP_PACKAGE to safePackage,
                                            Settings.EXTRA_CHANNEL_ID to channelId,
                                        ),
                                ),
                            )
                        }
                        add(
                            SystemIntentSpec(
                                action = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                                stringExtras = mapOf(Settings.EXTRA_APP_PACKAGE to safePackage),
                            ),
                        )
                        add(appDetailsSpec)
                    }
                }

                SystemPermissionDestination.APP_NOTIFICATIONS ->
                    listOf(
                        SystemIntentSpec(
                            action = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                            stringExtras = mapOf(Settings.EXTRA_APP_PACKAGE to safePackage),
                        ),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.TTS_SETTINGS ->
                    listOf(
                        SystemIntentSpec(action = ACTION_TTS_SETTINGS),
                        SystemIntentSpec(action = Settings.ACTION_ACCESSIBILITY_SETTINGS),
                        SystemIntentSpec(action = Settings.ACTION_SETTINGS, isAppDetailsFallback = true),
                    )

                SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS ->
                    listOf(
                        SystemIntentSpec(
                            action = ACTION_MANAGE_HEALTH_PERMISSIONS,
                            stringExtras = mapOf(Intent.EXTRA_PACKAGE_NAME to safePackage),
                        ),
                        SystemIntentSpec(action = HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS ->
                    listOf(
                        SystemIntentSpec(action = ACTION_MANAGE_HEALTH_PERMISSIONS),
                        SystemIntentSpec(action = HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS),
                        SystemIntentSpec(action = ACTION_MANAGE_HEALTH_DATA),
                        appDetailsSpec,
                    )

                SystemPermissionDestination.APP_DETAILS -> listOf(appDetailsSpec)
            }

        return SystemPermissionIntentPlan(
            destination = request.destination,
            candidates = candidates,
        )
    }

    fun toAndroidIntent(
        spec: SystemIntentSpec,
        newTask: Boolean = true,
    ): Intent =
        Intent(spec.action).apply {
            spec.dataUri?.let { data = Uri.parse(it) }
            spec.stringExtras.forEach { (key, value) -> putExtra(key, value) }
            if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}

internal inline fun probeSpecialPermissionSafely(checkGranted: () -> Boolean): SystemPermissionStatus =
    try {
        if (checkGranted()) {
            SystemPermissionStatus.GRANTED
        } else {
            SystemPermissionStatus.DENIED
        }
    } catch (_: SecurityException) {
        SystemPermissionStatus.UNAVAILABLE_ON_DEVICE
    }

/**
 * Android 14+ (API 34+) live permission probe with zero legacy pre-34 branches.
 */
internal class AndroidSystemPermissionProbe(
    context: Context,
) : SystemPermissionProbe {
    private val appContext = context.applicationContext

    override fun check(request: SystemPermissionRequest): SystemPermissionStatus =
        when (request.destination) {
            SystemPermissionDestination.ACCESSIBILITY ->
                probeSpecialPermissionSafely { PhoneAssist.isEnabled(appContext) }

            SystemPermissionDestination.OVERLAY ->
                probeSpecialPermissionSafely { Settings.canDrawOverlays(appContext) }

            SystemPermissionDestination.EXACT_ALARM ->
                probeSpecialPermissionSafely {
                    appContext.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
                }

            SystemPermissionDestination.ALL_FILES_ACCESS ->
                probeSpecialPermissionSafely { Environment.isExternalStorageManager() }

            SystemPermissionDestination.UNKNOWN_APP_SOURCES ->
                probeSpecialPermissionSafely { appContext.packageManager.canRequestPackageInstalls() }

            SystemPermissionDestination.NOTIFICATION_CHANNEL ->
                probeSpecialPermissionSafely {
                    val channel = request.channelId?.trim().orEmpty()
                    if (channel.isNotEmpty()) {
                        notificationAvailable(appContext, channel)
                    } else {
                        checkAppNotifications()
                    }
                }

            SystemPermissionDestination.APP_NOTIFICATIONS ->
                probeSpecialPermissionSafely { checkAppNotifications() }

            SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS,
            SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS,
            ->
                try {
                    when (HealthConnectClient.getSdkStatus(appContext)) {
                        HealthConnectClient.SDK_AVAILABLE -> SystemPermissionStatus.MANUAL_VERIFICATION_ONLY
                        else -> SystemPermissionStatus.UNAVAILABLE_ON_DEVICE
                    }
                } catch (_: SecurityException) {
                    SystemPermissionStatus.UNAVAILABLE_ON_DEVICE
                }

            SystemPermissionDestination.TTS_SETTINGS,
            SystemPermissionDestination.APP_DETAILS,
            -> SystemPermissionStatus.MANUAL_VERIFICATION_ONLY
        }

    suspend fun checkHealthConnectPermissions(requiredPermissions: Set<String>): SystemPermissionStatus {
        if (requiredPermissions.isEmpty()) return SystemPermissionStatus.GRANTED
        if (HealthConnectClient.getSdkStatus(appContext) != HealthConnectClient.SDK_AVAILABLE) {
            return SystemPermissionStatus.UNAVAILABLE_ON_DEVICE
        }
        return try {
            val client = HealthConnectClient.getOrCreate(appContext)
            val granted = client.permissionController.getGrantedPermissions()
            if (requiredPermissions.all { it in granted }) {
                SystemPermissionStatus.GRANTED
            } else {
                SystemPermissionStatus.DENIED
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            SystemPermissionStatus.DENIED
        } catch (_: Exception) {
            SystemPermissionStatus.UNAVAILABLE_ON_DEVICE
        }
    }

    private fun checkAppNotifications(): Boolean {
        val postGranted =
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        val manager = appContext.getSystemService(NotificationManager::class.java)
        return postGranted && manager?.areNotificationsEnabled() == true
    }
}

internal fun launchPermissionPlanWithFallback(
    plan: SystemPermissionIntentPlan,
    starter: (SystemIntentSpec) -> Unit,
): SystemPermissionLaunchResult {
    for ((index, spec) in plan.candidates.withIndex()) {
        try {
            starter(spec)
            return SystemPermissionLaunchResult.Launched(
                destination = plan.destination,
                matchedSpec = spec,
                usedFallback = index > 0,
            )
        } catch (_: ActivityNotFoundException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
    }
    return SystemPermissionLaunchResult.Failed(
        destination = plan.destination,
        reason = "设备未提供「${plan.destination.titleZh}」的系统设置入口",
    )
}

/**
 * Launches the first runnable Android settings intent from a [SystemPermissionIntentPlan] directly
 * via `startActivity` (avoiding `resolveActivity`, which fails on Android 14+ package visibility
 * for unqueried OEM/mainline settings actions like TTS & Health Connect), falling back to the next
 * candidate only on [ActivityNotFoundException] or [SecurityException].
 */
internal class AndroidSystemPermissionLauncher(
    context: Context,
    private val activityStarter: (Intent) -> Unit = { intent ->
        context.applicationContext.startActivity(intent)
    },
) : SystemPermissionLauncher {
    private val appContext = context.applicationContext

    override fun launch(plan: SystemPermissionIntentPlan): SystemPermissionLaunchResult =
        launchPermissionPlanWithFallback(plan) { spec ->
            val intent =
                if (plan.destination == SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS &&
                    spec.action == SystemPermissionRouter.ACTION_MANAGE_HEALTH_DATA
                ) {
                    HealthConnectClient
                        .getHealthConnectManageDataIntent(appContext)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                } else {
                    SystemPermissionRouter.toAndroidIntent(spec, newTask = true)
                }
            activityStarter(intent)
        }
}

/**
 * Coordinates direct system settings launch + automatic `ON_RESUME` re-verification on return.
 * Strictly guards against sticky initial `ON_RESUME`, stale generations, and never auto-replays
 * revoked actions upon re-grant.
 */
internal class SystemPermissionReturnCoordinator(
    private val packageName: String,
    private val probe: SystemPermissionProbe,
    private val launcher: SystemPermissionLauncher,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var generation = 0L
    private var sawPauseAfterLaunch = false
    private var pending: PendingSystemPermissionReturn? = null
    private val watchedRequests = linkedMapOf<SystemPermissionDestination, SystemPermissionRequest>()

    private val _statuses =
        MutableStateFlow<Map<SystemPermissionDestination, SystemPermissionStatus>>(emptyMap())
    val statuses: StateFlow<Map<SystemPermissionDestination, SystemPermissionStatus>> =
        _statuses.asStateFlow()

    private val _lastOutcome = MutableStateFlow<SystemPermissionReturnOutcome?>(null)
    val lastOutcome: StateFlow<SystemPermissionReturnOutcome?> = _lastOutcome.asStateFlow()

    fun watch(requests: Collection<SystemPermissionRequest>) {
        synchronized(lock) {
            watchedRequests.clear()
            requests.forEach { watchedRequests[it.destination] = it }
        }
        refreshWatched()
    }

    fun statusOf(request: SystemPermissionRequest): SystemPermissionStatus {
        val status = probe.check(request)
        synchronized(lock) {
            watchedRequests[request.destination] = request
            _statuses.value = _statuses.value + (request.destination to status)
        }
        return status
    }

    fun launch(request: SystemPermissionRequest): SystemPermissionLaunchResult {
        val statusBefore = probe.check(request)
        val plan = SystemPermissionRouter.planIntents(packageName, request)
        val launchResult = launcher.launch(plan)
        if (launchResult is SystemPermissionLaunchResult.Launched) {
            synchronized(lock) {
                generation++
                sawPauseAfterLaunch = false
                watchedRequests[request.destination] = request
                pending =
                    PendingSystemPermissionReturn(
                        request = request,
                        statusBeforeLaunch = statusBefore,
                        launchedAtMs = nowProvider(),
                        generation = generation,
                    )
                _statuses.value = _statuses.value + (request.destination to statusBefore)
            }
        }
        return launchResult
    }

    fun cancelPending() {
        synchronized(lock) {
            generation++
            pending = null
            sawPauseAfterLaunch = false
        }
    }

    fun onLifecycleEvent(event: Lifecycle.Event): SystemPermissionReturnOutcome? {
        return when (event) {
            Lifecycle.Event.ON_PAUSE -> {
                synchronized(lock) {
                    if (pending != null) sawPauseAfterLaunch = true
                }
                null
            }

            Lifecycle.Event.ON_RESUME -> {
                val activePending =
                    synchronized(lock) {
                        val current = pending
                        if (current != null && sawPauseAfterLaunch) {
                            pending = null
                            sawPauseAfterLaunch = false
                            current
                        } else {
                            null
                        }
                    }
                refreshWatched()
                if (activePending == null) return null
                val afterStatus = probe.check(activePending.request)
                synchronized(lock) {
                    _statuses.value = _statuses.value + (activePending.request.destination to afterStatus)
                }
                val outcome =
                    evaluateReturnOutcome(
                        destination = activePending.request.destination,
                        before = activePending.statusBeforeLaunch,
                        after = afterStatus,
                    )
                _lastOutcome.value = outcome
                outcome
            }

            else -> null
        }
    }

    fun refreshWatched(): Map<SystemPermissionDestination, SystemPermissionStatus> {
        val requests = synchronized(lock) { watchedRequests.values.toList() }
        if (requests.isEmpty()) return _statuses.value
        val updated =
            buildMap {
                putAll(_statuses.value)
                requests.forEach { req ->
                    put(req.destination, probe.check(req))
                }
            }
        _statuses.value = updated
        return updated
    }

    private fun evaluateReturnOutcome(
        destination: SystemPermissionDestination,
        before: SystemPermissionStatus,
        after: SystemPermissionStatus,
    ): SystemPermissionReturnOutcome =
        when {
            after == SystemPermissionStatus.MANUAL_VERIFICATION_ONLY ||
                after == SystemPermissionStatus.UNAVAILABLE_ON_DEVICE ->
                SystemPermissionReturnOutcome.CompletedReturn(destination, after)

            before != SystemPermissionStatus.GRANTED && after == SystemPermissionStatus.GRANTED ->
                SystemPermissionReturnOutcome.GrantedNow(destination)

            before == SystemPermissionStatus.GRANTED && after == SystemPermissionStatus.GRANTED ->
                SystemPermissionReturnOutcome.UnchangedGranted(destination)

            before == SystemPermissionStatus.GRANTED && after == SystemPermissionStatus.DENIED ->
                SystemPermissionReturnOutcome.RevokedNow(destination)

            else -> SystemPermissionReturnOutcome.StillDenied(destination)
        }
}

/**
 * Lifecycle-bound Compose helper that remembers a [SystemPermissionReturnCoordinator], automatically
 * observes `ON_PAUSE`/`ON_RESUME` to re-verify permissions upon returning from system Settings, and
 * forwards every return outcome to [onReturnOutcome].
 */
@Composable
internal fun rememberSystemPermissionRouter(
    watchedRequests: List<SystemPermissionRequest> = emptyList(),
    onReturnOutcome: (SystemPermissionReturnOutcome) -> Unit = {},
): SystemPermissionReturnCoordinator {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestCallback by rememberUpdatedState(onReturnOutcome)
    val coordinator =
        remember(context.applicationContext) {
            SystemPermissionReturnCoordinator(
                packageName = context.packageName,
                probe = AndroidSystemPermissionProbe(context),
                launcher = AndroidSystemPermissionLauncher(context),
            )
        }
    LaunchedEffect(coordinator, watchedRequests) {
        coordinator.watch(watchedRequests)
    }
    DisposableEffect(lifecycle, coordinator) {
        val observer =
            LifecycleEventObserver { _, event ->
                coordinator.onLifecycleEvent(event)?.let { outcome ->
                    latestCallback(outcome)
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            coordinator.cancelPending()
        }
    }
    return coordinator
}
