package app.hermes.android

import android.Manifest
import androidx.compose.runtime.Immutable
import androidx.lifecycle.Lifecycle

internal const val FIRST_LAUNCH_OS_VS_BOT_GRANT_NOTICE =
    "系统权限仅允许应用使用对应手机功能，不等同于自动授权给某个 Bot。各 Bot 的访问范围需在「手机授权」中单独设置，可随时暂停或撤销。"

internal const val FIRST_LAUNCH_RELEASE_INSTALL_PACKAGES_PERMISSION =
    "android.permission.REQUEST_INSTALL_PACKAGES"

internal const val FIRST_LAUNCH_SET_ALARM_PERMISSION =
    "com.android.alarm.permission.SET_ALARM"

internal const val FIRST_LAUNCH_RELEASE_UPDATE_NOTE =
    "正式版应用内更新会在需要时单独申请「安装未知应用」权限，不在本页默认清单内。"

internal enum class FirstLaunchPermissionCategory(
    val titleZh: String,
    val summaryZh: String,
) {
    RUNTIME_BATCH("常用设备权限", "可一次弹窗申请，也可按功能分别开启或跳过。"),
    SPECIAL_OS_SETTINGS("系统专属授权页", "需前往 Android 系统设置页开启，返回后自动检测状态。"),
    HEALTH_CONNECT("Health Connect 健康数据", "读写运动、心率、睡眠、身体指标及后台或历史健康数据。"),
    INSTALL_TIME("安装时自动授予", "基础运行权限在安装时已自动获得，无需你手动操作。"),
}

internal enum class FirstLaunchPermissionGroup(
    val id: String,
    val titleZh: String,
    val descriptionZh: String,
    val category: FirstLaunchPermissionCategory,
) {
    MEDIA("media", "图片与相册", "选择聊天图片或查看你允许的照片", FirstLaunchPermissionCategory.RUNTIME_BATCH),
    LOCATION("location", "位置", "按需获取大致或精确位置", FirstLaunchPermissionCategory.RUNTIME_BATCH),
    CALENDAR("calendar", "日历", "读取日程并在你允许时新建活动", FirstLaunchPermissionCategory.RUNTIME_BATCH),
    CONTACTS("contacts", "通讯录", "按关键词查找联系人信息", FirstLaunchPermissionCategory.RUNTIME_BATCH),
    NOTIFICATIONS("notifications", "通知", "接收任务完成、审批和提醒通知", FirstLaunchPermissionCategory.RUNTIME_BATCH),
    MICROPHONE("microphone", "麦克风", "语音输入与实时语音通话", FirstLaunchPermissionCategory.RUNTIME_BATCH),
    SPECIAL_OVERLAY("special_overlay", "悬浮窗", "在聊天外部显示会话气泡与快捷悬浮入口", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    SPECIAL_EXACT_ALARM("special_exact_alarm", "闹钟与提醒", "按准确时间触发本地提醒和倒计时", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    SPECIAL_ALL_FILES("special_all_files", "所有文件访问", "访问你明确授权的共享存储目录和文件", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    SPECIAL_ACCESSIBILITY("special_accessibility", "无障碍服务", "在授权范围内辅助读取和操作屏幕", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    HEALTH_READ("health_read", "健康数据读取", "步数、心率、睡眠、运动与营养等 24 项", FirstLaunchPermissionCategory.HEALTH_CONNECT),
    HEALTH_WRITE("health_write", "健康数据写入", "体重、体脂率、营养、饮水与正念 5 项", FirstLaunchPermissionCategory.HEALTH_CONNECT),
    HEALTH_EXTENDED("health_extended", "健康历史与后台", "后台读取与超过 30 天的历史记录（2 项）", FirstLaunchPermissionCategory.HEALTH_CONNECT),
    INSTALL_BASE("install_base", "基础网络与后台运行", "联网、闹钟、唤醒与前台服务（9 项）", FirstLaunchPermissionCategory.INSTALL_TIME),
}

@Immutable
internal data class FirstLaunchPermissionEntry(
    val id: String,
    val permissionName: String,
    val labelZh: String,
    val purposeZh: String,
    val category: FirstLaunchPermissionCategory,
    val group: FirstLaunchPermissionGroup,
    val specialDestination: SystemPermissionDestination? = null,
    val requiresUserAction: Boolean,
    val grantsBotAccess: Boolean = false,
    val manifestSource: String = "app/src/main/AndroidManifest.xml",
)

@Immutable
internal data class FirstLaunchCatalogCounts(
    val total: Int,
    val runtimeBatch: Int,
    val specialOs: Int,
    val healthConnect: Int,
    val installTime: Int,
)

internal enum class FirstLaunchPermissionItemStatus(
    val labelZh: String,
) {
    GRANTED("已开启"),
    DENIED("未开启"),
    SKIPPED("已跳过"),
    INSTALL_TIME_AUTO("安装自带"),
    UNAVAILABLE("当前不可用"),
    MANUAL_CHECK("待检测"),
}

/**
 * Snapshot of OS-level permission states for the first-launch checklist.
 * Strictly separate from Bot/Agent grants: [grantsBotAccess] is always false.
 */
@Immutable
internal data class FirstLaunchPermissionSnapshot(
    val runtimeGranted: Map<String, Boolean> = emptyMap(),
    val specialStatuses: Map<SystemPermissionDestination, SystemPermissionStatus> = emptyMap(),
    val healthAvailability: HealthConnectAvailability = HealthConnectAvailability.Unavailable,
    val healthGranted: Set<String> = emptySet(),
    val healthLoaded: Boolean = false,
    val skippedGroupIds: Set<String> = emptySet(),
) {
    val grantsBotAccess: Boolean
        get() = false
}

@Immutable
internal data class FirstLaunchGroupSummary(
    val group: FirstLaunchPermissionGroup,
    val grantedCount: Int,
    val totalCount: Int,
    val skipped: Boolean,
    val partialMediaAccess: Boolean = false,
    val unavailable: Boolean = false,
    val statusTextZh: String,
)

@Immutable
internal data class FirstLaunchProgressSummary(
    val totalEntries: Int,
    val runtimeGrantedCount: Int,
    val runtimeTotalCount: Int,
    val specialGrantedCount: Int,
    val specialTotalCount: Int,
    val healthGrantedCount: Int,
    val healthTotalCount: Int,
    val installTimeCount: Int,
    val skippedGroupCount: Int,
    val healthAvailability: HealthConnectAvailability,
    val grantsBotAccess: Boolean = false,
)

/**
 * Accurate inventory of every permission and OS-mandated service in `app/src/main/AndroidManifest.xml`:
 * - 9 batchable normal runtime permissions
 * - 4 special OS settings pages (3 `<uses-permission>` + 1 `.PhoneAssistService` accessibility binding)
 * - 31 Health Connect permissions derived from [HealthConnectPermissionCatalog]
 * - 9 install-time permissions
 * Total = 53 entries (52 `<uses-permission>` + 1 accessibility service).
 *
 * `app/src/release/AndroidManifest.xml` additionally declares `REQUEST_INSTALL_PACKAGES` solely for
 * release APK in-app updates; it is intentionally excluded from the 53 `main` manifest entries.
 */
internal object FirstLaunchPermissionsCatalog {
    val runtimeBatchEntries: List<FirstLaunchPermissionEntry> =
        listOf(
            FirstLaunchPermissionEntry(
                id = "runtime.read_media_images",
                permissionName = Manifest.permission.READ_MEDIA_IMAGES,
                labelZh = "读取图片",
                purposeZh = "选择和读取相册中的图片",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.MEDIA,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.read_media_visual_user_selected",
                permissionName = Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                labelZh = "仅访问所选图片",
                purposeZh = "仅授权你勾选的部分照片",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.MEDIA,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.access_coarse_location",
                permissionName = Manifest.permission.ACCESS_COARSE_LOCATION,
                labelZh = "大致位置",
                purposeZh = "按需获取城市或区域级位置",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.LOCATION,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.access_fine_location",
                permissionName = Manifest.permission.ACCESS_FINE_LOCATION,
                labelZh = "精确位置",
                purposeZh = "按需获取精确定位用于查询与提醒",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.LOCATION,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.read_calendar",
                permissionName = Manifest.permission.READ_CALENDAR,
                labelZh = "读取日历",
                purposeZh = "查看设备中的日历与日程",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.CALENDAR,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.write_calendar",
                permissionName = Manifest.permission.WRITE_CALENDAR,
                labelZh = "写入日历",
                purposeZh = "在你允许时向日历新建日程",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.CALENDAR,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.read_contacts",
                permissionName = Manifest.permission.READ_CONTACTS,
                labelZh = "读取通讯录",
                purposeZh = "按关键词查找所需联系人",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.CONTACTS,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.post_notifications",
                permissionName = Manifest.permission.POST_NOTIFICATIONS,
                labelZh = "发送通知",
                purposeZh = "接收任务完成、审批与提醒通知",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.NOTIFICATIONS,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.record_audio",
                permissionName = Manifest.permission.RECORD_AUDIO,
                labelZh = "麦克风录音",
                purposeZh = "语音输入与实时语音通话",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.MICROPHONE,
                requiresUserAction = true,
            ),
        )

    val specialOsEntries: List<FirstLaunchPermissionEntry> =
        listOf(
            FirstLaunchPermissionEntry(
                id = "special.overlay",
                permissionName = Manifest.permission.SYSTEM_ALERT_WINDOW,
                labelZh = "悬浮窗",
                purposeZh = "在聊天外部显示会话气泡与实时悬浮窗",
                category = FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS,
                group = FirstLaunchPermissionGroup.SPECIAL_OVERLAY,
                specialDestination = SystemPermissionDestination.OVERLAY,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "special.exact_alarm",
                permissionName = Manifest.permission.SCHEDULE_EXACT_ALARM,
                labelZh = "闹钟与提醒",
                purposeZh = "按准确时间触发本地提醒与倒计时",
                category = FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS,
                group = FirstLaunchPermissionGroup.SPECIAL_EXACT_ALARM,
                specialDestination = SystemPermissionDestination.EXACT_ALARM,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "special.all_files_access",
                permissionName = Manifest.permission.MANAGE_EXTERNAL_STORAGE,
                labelZh = "所有文件访问",
                purposeZh = "访问你明确授权的共享存储目录与文件",
                category = FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS,
                group = FirstLaunchPermissionGroup.SPECIAL_ALL_FILES,
                specialDestination = SystemPermissionDestination.ALL_FILES_ACCESS,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "special.accessibility",
                permissionName = Manifest.permission.BIND_ACCESSIBILITY_SERVICE,
                labelZh = "无障碍服务",
                purposeZh = "用于屏幕辅助读取与授权范围内的手机交互",
                category = FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS,
                group = FirstLaunchPermissionGroup.SPECIAL_ACCESSIBILITY,
                specialDestination = SystemPermissionDestination.ACCESSIBILITY,
                requiresUserAction = true,
                manifestSource = "app/src/main/AndroidManifest.xml (service:.PhoneAssistService)",
            ),
        )

    val healthConnectEntries: List<FirstLaunchPermissionEntry> by lazy {
        val readPerms =
            HealthConnectPermissionCatalog
                .requiredReadPermissions(HEALTH_ANDROID_SUPPORTED_METRICS)
                .sorted()
        val writePerms =
            HealthConnectPermissionCatalog
                .requiredWritePermissions(UPSTREAM_HEALTH_WRITE_METRICS)
                .sorted()
        val extendedPerms =
            listOf(
                HealthConnectPermissionCatalog.backgroundReadPermission,
                HealthConnectPermissionCatalog.historyReadPermission,
            )
        buildList {
            readPerms.forEach { perm ->
                add(
                    FirstLaunchPermissionEntry(
                        id = "health.${perm.substringAfterLast('.').lowercase()}",
                        permissionName = perm,
                        labelZh = healthPermissionLabelZh(perm),
                        purposeZh = "读取 Health Connect 中的对应健康数据",
                        category = FirstLaunchPermissionCategory.HEALTH_CONNECT,
                        group = FirstLaunchPermissionGroup.HEALTH_READ,
                        requiresUserAction = true,
                    ),
                )
            }
            writePerms.forEach { perm ->
                add(
                    FirstLaunchPermissionEntry(
                        id = "health.${perm.substringAfterLast('.').lowercase()}",
                        permissionName = perm,
                        labelZh = healthPermissionLabelZh(perm),
                        purposeZh = "向 Health Connect 写入对应健康记录",
                        category = FirstLaunchPermissionCategory.HEALTH_CONNECT,
                        group = FirstLaunchPermissionGroup.HEALTH_WRITE,
                        requiresUserAction = true,
                    ),
                )
            }
            extendedPerms.forEach { perm ->
                add(
                    FirstLaunchPermissionEntry(
                        id = "health.${perm.substringAfterLast('.').lowercase()}",
                        permissionName = perm,
                        labelZh = healthPermissionLabelZh(perm),
                        purposeZh =
                            if (perm == HealthConnectPermissionCatalog.backgroundReadPermission) {
                                "在后台任务中按授权读取健康数据"
                            } else {
                                "读取超过 30 天的历史健康记录"
                            },
                        category = FirstLaunchPermissionCategory.HEALTH_CONNECT,
                        group = FirstLaunchPermissionGroup.HEALTH_EXTENDED,
                        requiresUserAction = true,
                    ),
                )
            }
        }
    }

    val installTimeEntries: List<FirstLaunchPermissionEntry> =
        listOf(
            FirstLaunchPermissionEntry(
                id = "install.internet",
                permissionName = Manifest.permission.INTERNET,
                labelZh = "访问网络",
                purposeZh = "连接 Hermes 服务器、模型服务和网页",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.access_network_state",
                permissionName = Manifest.permission.ACCESS_NETWORK_STATE,
                labelZh = "查看网络状态",
                purposeZh = "识别断网与恢复并及时更新连接状态",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.set_alarm",
                permissionName = FIRST_LAUNCH_SET_ALARM_PERMISSION,
                labelZh = "打开系统闹钟",
                purposeZh = "调用系统时钟创建闹钟与计时器",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.receive_boot_completed",
                permissionName = Manifest.permission.RECEIVE_BOOT_COMPLETED,
                labelZh = "开机恢复提醒",
                purposeZh = "设备重启后恢复已设置的本地提醒",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.wake_lock",
                permissionName = Manifest.permission.WAKE_LOCK,
                labelZh = "保持短暂唤醒",
                purposeZh = "避免提醒或后台同步在中途被系统打断",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.foreground_service",
                permissionName = Manifest.permission.FOREGROUND_SERVICE,
                labelZh = "前台任务运行",
                purposeZh = "在通知栏可见的前提下保持语音或同步运行",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.foreground_service_data_sync",
                permissionName = Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC,
                labelZh = "后台数据同步",
                purposeZh = "支持已授权的后台连接器同步任务",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.foreground_service_media_playback",
                permissionName = Manifest.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK,
                labelZh = "实时语音保活",
                purposeZh = "支持语音播放与实时对话期间不中断",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
            FirstLaunchPermissionEntry(
                id = "install.modify_audio_settings",
                permissionName = Manifest.permission.MODIFY_AUDIO_SETTINGS,
                labelZh = "切换音频设备",
                purposeZh = "实时语音通话时切换听筒、扬声器或耳机",
                category = FirstLaunchPermissionCategory.INSTALL_TIME,
                group = FirstLaunchPermissionGroup.INSTALL_BASE,
                requiresUserAction = false,
            ),
        )

    val allEntries: List<FirstLaunchPermissionEntry> by lazy {
        runtimeBatchEntries + specialOsEntries + healthConnectEntries + installTimeEntries
    }

    val allBatchableRuntimePermissions: List<String> =
        runtimeBatchEntries.map(FirstLaunchPermissionEntry::permissionName)

    val allHealthConnectPermissionNames: Set<String> by lazy {
        healthConnectEntries.mapTo(linkedSetOf(), FirstLaunchPermissionEntry::permissionName)
    }

    val specialPermissionRequests: List<SystemPermissionRequest> =
        specialOsEntries.mapNotNull { entry ->
            entry.specialDestination?.let { destination ->
                SystemPermissionRequest(destination = destination, rationaleZh = entry.purposeZh)
            }
        }

    val runtimeGroups: List<FirstLaunchPermissionGroup> =
        FirstLaunchPermissionGroup.entries.filter { it.category == FirstLaunchPermissionCategory.RUNTIME_BATCH }

    val specialGroups: List<FirstLaunchPermissionGroup> =
        FirstLaunchPermissionGroup.entries.filter { it.category == FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS }

    val healthGroups: List<FirstLaunchPermissionGroup> =
        FirstLaunchPermissionGroup.entries.filter { it.category == FirstLaunchPermissionCategory.HEALTH_CONNECT }

    val counts: FirstLaunchCatalogCounts by lazy {
        FirstLaunchCatalogCounts(
            total = allEntries.size,
            runtimeBatch = runtimeBatchEntries.size,
            specialOs = specialOsEntries.size,
            healthConnect = healthConnectEntries.size,
            installTime = installTimeEntries.size,
        )
    }

    fun entriesForGroup(group: FirstLaunchPermissionGroup): List<FirstLaunchPermissionEntry> = allEntries.filter { it.group == group }

    fun pendingRuntimePermissions(snapshot: FirstLaunchPermissionSnapshot): List<String> =
        runtimeBatchEntries
            .filter { it.group.id !in snapshot.skippedGroupIds && snapshot.runtimeGranted[it.permissionName] != true }
            .map(FirstLaunchPermissionEntry::permissionName)

    fun pendingRuntimePermissionsForGroup(
        group: FirstLaunchPermissionGroup,
        snapshot: FirstLaunchPermissionSnapshot,
    ): List<String> =
        runtimeBatchEntries
            .filter { it.group == group && snapshot.runtimeGranted[it.permissionName] != true }
            .map(FirstLaunchPermissionEntry::permissionName)

    fun pendingHealthPermissions(snapshot: FirstLaunchPermissionSnapshot): Set<String> {
        if (snapshot.healthAvailability != HealthConnectAvailability.Available) return emptySet()
        return healthConnectEntries
            .filter { it.group.id !in snapshot.skippedGroupIds && it.permissionName !in snapshot.healthGranted }
            .mapTo(linkedSetOf(), FirstLaunchPermissionEntry::permissionName)
    }

    fun evaluateEntryStatus(
        entry: FirstLaunchPermissionEntry,
        snapshot: FirstLaunchPermissionSnapshot,
    ): FirstLaunchPermissionItemStatus =
        when (entry.category) {
            FirstLaunchPermissionCategory.INSTALL_TIME -> FirstLaunchPermissionItemStatus.INSTALL_TIME_AUTO
            FirstLaunchPermissionCategory.RUNTIME_BATCH ->
                when {
                    snapshot.runtimeGranted[entry.permissionName] == true -> FirstLaunchPermissionItemStatus.GRANTED
                    entry.group.id in snapshot.skippedGroupIds -> FirstLaunchPermissionItemStatus.SKIPPED
                    else -> FirstLaunchPermissionItemStatus.DENIED
                }
            FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS -> {
                val osStatus = entry.specialDestination?.let { snapshot.specialStatuses[it] }
                when {
                    osStatus == SystemPermissionStatus.GRANTED -> FirstLaunchPermissionItemStatus.GRANTED
                    entry.group.id in snapshot.skippedGroupIds -> FirstLaunchPermissionItemStatus.SKIPPED
                    osStatus == SystemPermissionStatus.UNAVAILABLE_ON_DEVICE -> FirstLaunchPermissionItemStatus.UNAVAILABLE
                    osStatus == SystemPermissionStatus.MANUAL_VERIFICATION_ONLY -> FirstLaunchPermissionItemStatus.MANUAL_CHECK
                    else -> FirstLaunchPermissionItemStatus.DENIED
                }
            }
            FirstLaunchPermissionCategory.HEALTH_CONNECT ->
                when {
                    snapshot.healthAvailability != HealthConnectAvailability.Available ->
                        if (entry.group.id in snapshot.skippedGroupIds) {
                            FirstLaunchPermissionItemStatus.SKIPPED
                        } else {
                            FirstLaunchPermissionItemStatus.UNAVAILABLE
                        }
                    !snapshot.healthLoaded ->
                        if (entry.group.id in snapshot.skippedGroupIds) {
                            FirstLaunchPermissionItemStatus.SKIPPED
                        } else {
                            FirstLaunchPermissionItemStatus.MANUAL_CHECK
                        }
                    entry.permissionName in snapshot.healthGranted -> FirstLaunchPermissionItemStatus.GRANTED
                    entry.group.id in snapshot.skippedGroupIds -> FirstLaunchPermissionItemStatus.SKIPPED
                    else -> FirstLaunchPermissionItemStatus.DENIED
                }
        }

    fun evaluateGroupSummary(
        group: FirstLaunchPermissionGroup,
        snapshot: FirstLaunchPermissionSnapshot,
    ): FirstLaunchGroupSummary {
        val entries = entriesForGroup(group)
        val grantedCount = entries.count { evaluateEntryStatus(it, snapshot) == FirstLaunchPermissionItemStatus.GRANTED }
        val skipped = group.id in snapshot.skippedGroupIds
        val partialMediaAccess =
            group == FirstLaunchPermissionGroup.MEDIA &&
                snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_IMAGES] != true &&
                snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true
        val unavailable =
            group.category == FirstLaunchPermissionCategory.HEALTH_CONNECT &&
                snapshot.healthAvailability != HealthConnectAvailability.Available
        val statusTextZh =
            when {
                group.category == FirstLaunchPermissionCategory.INSTALL_TIME -> "安装自带（${entries.size}）"
                grantedCount == entries.size -> "已开启"
                partialMediaAccess -> "已允许所选图片"
                skipped -> "已跳过"
                unavailable ->
                    if (snapshot.healthAvailability == HealthConnectAvailability.ProviderUpdateRequired) {
                        "需更新 Health Connect"
                    } else {
                        "设备未提供"
                    }
                group.category == FirstLaunchPermissionCategory.HEALTH_CONNECT && !snapshot.healthLoaded -> "待检测"
                grantedCount > 0 -> "已开启 $grantedCount/${entries.size}"
                else -> "未开启"
            }
        return FirstLaunchGroupSummary(
            group = group,
            grantedCount = grantedCount,
            totalCount = entries.size,
            skipped = skipped,
            partialMediaAccess = partialMediaAccess,
            unavailable = unavailable,
            statusTextZh = statusTextZh,
        )
    }

    fun summarize(snapshot: FirstLaunchPermissionSnapshot): FirstLaunchProgressSummary {
        val runtimeGranted =
            runtimeBatchEntries.count { evaluateEntryStatus(it, snapshot) == FirstLaunchPermissionItemStatus.GRANTED }
        val specialGranted =
            specialOsEntries.count { evaluateEntryStatus(it, snapshot) == FirstLaunchPermissionItemStatus.GRANTED }
        val healthGranted =
            healthConnectEntries.count { evaluateEntryStatus(it, snapshot) == FirstLaunchPermissionItemStatus.GRANTED }
        val skippedGroupCount =
            FirstLaunchPermissionGroup.entries.count { group ->
                group.category != FirstLaunchPermissionCategory.INSTALL_TIME &&
                    group.id in snapshot.skippedGroupIds
            }
        return FirstLaunchProgressSummary(
            totalEntries = allEntries.size,
            runtimeGrantedCount = runtimeGranted,
            runtimeTotalCount = runtimeBatchEntries.size,
            specialGrantedCount = specialGranted,
            specialTotalCount = specialOsEntries.size,
            healthGrantedCount = healthGranted,
            healthTotalCount = healthConnectEntries.size,
            installTimeCount = installTimeEntries.size,
            skippedGroupCount = skippedGroupCount,
            healthAvailability = snapshot.healthAvailability,
            grantsBotAccess = false,
        )
    }

    private fun healthPermissionLabelZh(permission: String): String =
        when (permission.substringAfterLast('.')) {
            "READ_STEPS" -> "步数（读取）"
            "READ_DISTANCE" -> "距离（读取）"
            "READ_EXERCISE" -> "锻炼与运动（读取）"
            "READ_FLOORS_CLIMBED" -> "已爬楼层（读取）"
            "READ_ACTIVE_CALORIES_BURNED" -> "活动能量（读取）"
            "READ_BASAL_METABOLIC_RATE" -> "基础代谢率（读取）"
            "READ_TOTAL_CALORIES_BURNED" -> "总能量消耗（读取）"
            "READ_HEART_RATE" -> "心率（读取）"
            "READ_RESTING_HEART_RATE" -> "静息心率（读取）"
            "READ_HEART_RATE_VARIABILITY" -> "心率变异性（读取）"
            "READ_VO2_MAX" -> "最大摄氧量（读取）"
            "READ_RESPIRATORY_RATE" -> "呼吸频率（读取）"
            "READ_OXYGEN_SATURATION" -> "血氧饱和度（读取）"
            "READ_BLOOD_PRESSURE" -> "血压（读取）"
            "READ_BLOOD_GLUCOSE" -> "血糖（读取）"
            "READ_SKIN_TEMPERATURE" -> "皮肤温度（读取）"
            "READ_WEIGHT" -> "体重（读取）"
            "READ_BODY_FAT" -> "体脂率（读取）"
            "READ_LEAN_BODY_MASS" -> "去脂体重（读取）"
            "READ_HEIGHT" -> "身高（读取）"
            "READ_SLEEP" -> "睡眠（读取）"
            "READ_MINDFULNESS" -> "正念冥想（读取）"
            "READ_NUTRITION" -> "营养摄入（读取）"
            "READ_HYDRATION" -> "饮水量（读取）"
            "WRITE_WEIGHT" -> "体重（写入）"
            "WRITE_BODY_FAT" -> "体脂率（写入）"
            "WRITE_NUTRITION" -> "营养摄入（写入）"
            "WRITE_HYDRATION" -> "饮水量（写入）"
            "WRITE_MINDFULNESS" -> "正念冥想（写入）"
            "READ_HEALTH_DATA_IN_BACKGROUND" -> "后台读取健康数据"
            "READ_HEALTH_DATA_HISTORY" -> "历史健康数据（超过 30 天）"
            else -> permission.substringAfterLast('.')
        }
}

internal enum class FirstLaunchCapabilityKind {
    RUNTIME,
    HEALTH_CONNECT,
    SPECIAL_OS,
}

/**
 * User-selectable capabilities shown on the unified installation-wide first-launch screen.
 * Install-time permissions are intentionally excluded here and tucked behind the collapsible details view.
 */
internal enum class FirstLaunchSelectableCapability(
    val id: String,
    val titleZh: String,
    val summaryZh: String,
    val kind: FirstLaunchCapabilityKind,
    val runtimePermissions: List<String> = emptyList(),
    val specialDestination: SystemPermissionDestination? = null,
    val groupIds: Set<String> = emptySet(),
    val requiresReleaseInstallPermission: Boolean = false,
) {
    NOTIFICATIONS(
        id = "notifications",
        titleZh = "通知提醒",
        summaryZh = "接收任务完成、审批与提醒",
        kind = FirstLaunchCapabilityKind.RUNTIME,
        runtimePermissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
        groupIds = setOf(FirstLaunchPermissionGroup.NOTIFICATIONS.id),
    ),
    MICROPHONE(
        id = "microphone",
        titleZh = "语音与麦克风",
        summaryZh = "语音输入与实时通话",
        kind = FirstLaunchCapabilityKind.RUNTIME,
        runtimePermissions = listOf(Manifest.permission.RECORD_AUDIO),
        groupIds = setOf(FirstLaunchPermissionGroup.MICROPHONE.id),
    ),
    MEDIA(
        id = "media",
        titleZh = "图片与相册",
        summaryZh = "选择聊天图片或允许访问部分照片",
        kind = FirstLaunchCapabilityKind.RUNTIME,
        runtimePermissions =
            listOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            ),
        groupIds = setOf(FirstLaunchPermissionGroup.MEDIA.id),
    ),
    LOCATION(
        id = "location",
        titleZh = "位置",
        summaryZh = "按需获取大致或精确位置",
        kind = FirstLaunchCapabilityKind.RUNTIME,
        runtimePermissions =
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
        groupIds = setOf(FirstLaunchPermissionGroup.LOCATION.id),
    ),
    CALENDAR(
        id = "calendar",
        titleZh = "日历",
        summaryZh = "读取日程并在你允许时新建活动",
        kind = FirstLaunchCapabilityKind.RUNTIME,
        runtimePermissions =
            listOf(
                Manifest.permission.READ_CALENDAR,
                Manifest.permission.WRITE_CALENDAR,
            ),
        groupIds = setOf(FirstLaunchPermissionGroup.CALENDAR.id),
    ),
    CONTACTS(
        id = "contacts",
        titleZh = "通讯录",
        summaryZh = "按关键词查找联系人",
        kind = FirstLaunchCapabilityKind.RUNTIME,
        runtimePermissions = listOf(Manifest.permission.READ_CONTACTS),
        groupIds = setOf(FirstLaunchPermissionGroup.CONTACTS.id),
    ),
    HEALTH_CONNECT(
        id = "health_connect",
        titleZh = "健康数据",
        summaryZh = "按需读写 Health Connect 中的运动、睡眠与身体指标",
        kind = FirstLaunchCapabilityKind.HEALTH_CONNECT,
        groupIds =
            setOf(
                FirstLaunchPermissionGroup.HEALTH_READ.id,
                FirstLaunchPermissionGroup.HEALTH_WRITE.id,
                FirstLaunchPermissionGroup.HEALTH_EXTENDED.id,
            ),
    ),
    OVERLAY(
        id = "special_overlay",
        titleZh = "悬浮窗",
        summaryZh = "在聊天外显示气泡与快捷悬浮入口",
        kind = FirstLaunchCapabilityKind.SPECIAL_OS,
        specialDestination = SystemPermissionDestination.OVERLAY,
        groupIds = setOf(FirstLaunchPermissionGroup.SPECIAL_OVERLAY.id),
    ),
    EXACT_ALARM(
        id = "special_exact_alarm",
        titleZh = "闹钟与提醒",
        summaryZh = "按准确时间触发本地提醒",
        kind = FirstLaunchCapabilityKind.SPECIAL_OS,
        specialDestination = SystemPermissionDestination.EXACT_ALARM,
        groupIds = setOf(FirstLaunchPermissionGroup.SPECIAL_EXACT_ALARM.id),
    ),
    ALL_FILES_ACCESS(
        id = "special_all_files",
        titleZh = "所有文件访问",
        summaryZh = "访问你明确授权的共享存储目录",
        kind = FirstLaunchCapabilityKind.SPECIAL_OS,
        specialDestination = SystemPermissionDestination.ALL_FILES_ACCESS,
        groupIds = setOf(FirstLaunchPermissionGroup.SPECIAL_ALL_FILES.id),
    ),
    ACCESSIBILITY(
        id = "special_accessibility",
        titleZh = "无障碍服务",
        summaryZh = "在授权范围内辅助读取和操作屏幕",
        kind = FirstLaunchCapabilityKind.SPECIAL_OS,
        specialDestination = SystemPermissionDestination.ACCESSIBILITY,
        groupIds = setOf(FirstLaunchPermissionGroup.SPECIAL_ACCESSIBILITY.id),
    ),
    UNKNOWN_APP_SOURCES(
        id = "special_unknown_sources",
        titleZh = "安装未知应用",
        summaryZh = "安装已校验签名的官方客户端更新包",
        kind = FirstLaunchCapabilityKind.SPECIAL_OS,
        specialDestination = SystemPermissionDestination.UNKNOWN_APP_SOURCES,
        groupIds = setOf("special_unknown_sources"),
        requiresReleaseInstallPermission = true,
    ),
}

internal fun firstLaunchSelectableCapabilities(includeUnknownAppSources: Boolean = false): List<FirstLaunchSelectableCapability> =
    FirstLaunchSelectableCapability.entries.filter {
        !it.requiresReleaseInstallPermission || includeUnknownAppSources
    }

internal sealed interface FirstLaunchQueueStep {
    val id: String
    val labelZh: String

    data class RuntimeBatch(
        val capabilityIds: Set<String>,
        val permissions: List<String>,
    ) : FirstLaunchQueueStep {
        override val id: String = KIND_RUNTIME_BATCH
        override val labelZh: String = "常用设备权限"
    }

    data class HealthConnectBatch(
        val permissions: Set<String>,
    ) : FirstLaunchQueueStep {
        override val id: String = FirstLaunchSelectableCapability.HEALTH_CONNECT.id
        override val labelZh: String = FirstLaunchSelectableCapability.HEALTH_CONNECT.titleZh
    }

    data class SpecialSetting(
        val capability: FirstLaunchSelectableCapability,
        val destination: SystemPermissionDestination,
    ) : FirstLaunchQueueStep {
        override val id: String = capability.id
        override val labelZh: String = capability.titleZh
    }

    fun toPersistedState(): FirstLaunchPersistedQueueState =
        when (this) {
            is RuntimeBatch ->
                FirstLaunchPersistedQueueState(
                    active = true,
                    currentStepKind = KIND_RUNTIME_BATCH,
                    currentStepId = id,
                    currentStepMemberIds = capabilityIds + permissions,
                )
            is HealthConnectBatch ->
                FirstLaunchPersistedQueueState(
                    active = true,
                    currentStepKind = KIND_HEALTH_CONNECT,
                    currentStepId = id,
                    currentStepMemberIds = setOf(id),
                )
            is SpecialSetting ->
                FirstLaunchPersistedQueueState(
                    active = true,
                    currentStepKind = KIND_SPECIAL_SETTING,
                    currentStepId = capability.id,
                    currentStepMemberIds = setOf(capability.id),
                )
        }

    companion object {
        const val KIND_RUNTIME_BATCH = "runtime_batch"
        const val KIND_HEALTH_CONNECT = "health_connect"
        const val KIND_SPECIAL_SETTING = "special_setting"
    }
}

@Immutable
internal data class FirstLaunchPersistedQueueState(
    val active: Boolean = false,
    val currentStepKind: String? = null,
    val currentStepId: String? = null,
    val currentStepMemberIds: Set<String> = emptySet(),
) {
    val hasInFlightStep: Boolean
        get() = active && !currentStepKind.isNullOrBlank()
}

internal enum class FirstLaunchStepResolution {
    GRANTED,
    PARTIAL,
    DENIED,
    SKIPPED,
    UNAVAILABLE,
}

@Immutable
internal data class FirstLaunchQueueSummary(
    val completed: Boolean,
    val cancelledByUser: Boolean,
    val grantedCount: Int,
    val partialCount: Int,
    val deniedCount: Int,
    val skippedCount: Int,
    val unavailableCount: Int,
    val attemptedIds: Set<String>,
    val statusNoticeZh: String,
)

/**
 * Pure sequential authorization queue for the installation-wide first-launch flow:
 * 1) Single batch of selected missing runtime permissions
 * 2) Health Connect permission contract (if selected, available, and missing)
 * 3) Selected missing special OS settings pages opened one at a time on `ON_RESUME`
 *
 * Every denied, skipped, unavailable, or attempted item is recorded immediately and never re-prompted.
 */
internal class FirstLaunchPermissionQueue {
    private val steps = ArrayDeque<FirstLaunchQueueStep>()
    private val outcomes = linkedMapOf<String, FirstLaunchStepResolution>()
    private val attempted = linkedSetOf<String>()
    private var initialTotal = 0
    private var cancelledByUser = false
    private var started = false

    var currentStep: FirstLaunchQueueStep? = null
        private set

    val attemptedIds: Set<String>
        get() = attempted.toSet()

    val totalSteps: Int
        get() = initialTotal

    val stepIndex: Int
        get() = if (currentStep == null) 0 else (initialTotal - steps.size).coerceAtLeast(1)

    val isActive: Boolean
        get() = currentStep != null

    val isFinished: Boolean
        get() = started && currentStep == null

    fun start(
        selectedIds: Set<String>,
        snapshot: FirstLaunchPermissionSnapshot,
        availableCapabilities: List<FirstLaunchSelectableCapability>,
        previouslyAttemptedIds: Set<String> = emptySet(),
    ): FirstLaunchQueueStep? {
        outcomes.clear()
        return buildRemainingQueue(
            selectedIds = selectedIds,
            snapshot = snapshot,
            availableCapabilities = availableCapabilities,
            previouslyAttemptedIds = previouslyAttemptedIds,
        )
    }

    /**
     * Reconciles a persisted mid-queue in-flight step against live OS state after process recreation,
     * records that interrupted step as attempted (never re-prompting denied items), and enqueues
     * only the remaining unattempted selected capabilities.
     */
    fun reconcileAndResume(
        persistedState: FirstLaunchPersistedQueueState,
        selectedIds: Set<String>,
        snapshot: FirstLaunchPermissionSnapshot,
        availableCapabilities: List<FirstLaunchSelectableCapability>,
        previouslyAttemptedIds: Set<String> = emptySet(),
    ): FirstLaunchQueueStep? {
        if (!persistedState.active) return null
        outcomes.clear()
        val reconciledAttempted = linkedSetOf<String>()
        reconciledAttempted.addAll(previouslyAttemptedIds)
        if (persistedState.hasInFlightStep) {
            reconciledAttempted.addAll(persistedState.currentStepMemberIds)
            persistedState.currentStepId?.takeIf(String::isNotBlank)?.let(reconciledAttempted::add)
            reconcileInterruptedStep(persistedState, snapshot, availableCapabilities)
        }
        return buildRemainingQueue(
            selectedIds = selectedIds,
            snapshot = snapshot,
            availableCapabilities = availableCapabilities,
            previouslyAttemptedIds = reconciledAttempted,
        )
    }

    private fun reconcileInterruptedStep(
        persistedState: FirstLaunchPersistedQueueState,
        snapshot: FirstLaunchPermissionSnapshot,
        availableCapabilities: List<FirstLaunchSelectableCapability>,
    ) {
        when (persistedState.currentStepKind) {
            FirstLaunchQueueStep.KIND_RUNTIME_BATCH -> {
                for (capability in availableCapabilities) {
                    if (capability.kind != FirstLaunchCapabilityKind.RUNTIME) continue
                    if (capability.id !in persistedState.currentStepMemberIds) continue
                    val grantedFlags = capability.runtimePermissions.map { snapshot.runtimeGranted[it] == true }
                    outcomes[capability.id] =
                        when {
                            grantedFlags.all { it } -> FirstLaunchStepResolution.GRANTED
                            grantedFlags.any { it } -> FirstLaunchStepResolution.PARTIAL
                            else -> FirstLaunchStepResolution.DENIED
                        }
                }
            }
            FirstLaunchQueueStep.KIND_HEALTH_CONNECT -> {
                val id = FirstLaunchSelectableCapability.HEALTH_CONNECT.id
                outcomes[id] =
                    when {
                        snapshot.healthAvailability != HealthConnectAvailability.Available ->
                            FirstLaunchStepResolution.UNAVAILABLE
                        FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames.all {
                            it in snapshot.healthGranted
                        } -> FirstLaunchStepResolution.GRANTED
                        snapshot.healthGranted.isNotEmpty() -> FirstLaunchStepResolution.PARTIAL
                        else -> FirstLaunchStepResolution.DENIED
                    }
            }
            FirstLaunchQueueStep.KIND_SPECIAL_SETTING -> {
                val capId = persistedState.currentStepId ?: return
                val capability = availableCapabilities.firstOrNull { it.id == capId } ?: return
                val destination = capability.specialDestination ?: return
                outcomes[capId] =
                    when (snapshot.specialStatuses[destination]) {
                        SystemPermissionStatus.GRANTED -> FirstLaunchStepResolution.GRANTED
                        SystemPermissionStatus.UNAVAILABLE_ON_DEVICE -> FirstLaunchStepResolution.UNAVAILABLE
                        else -> FirstLaunchStepResolution.DENIED
                    }
            }
        }
    }

    private fun buildRemainingQueue(
        selectedIds: Set<String>,
        snapshot: FirstLaunchPermissionSnapshot,
        availableCapabilities: List<FirstLaunchSelectableCapability>,
        previouslyAttemptedIds: Set<String>,
    ): FirstLaunchQueueStep? {
        steps.clear()
        attempted.clear()
        attempted.addAll(previouslyAttemptedIds)
        cancelledByUser = false
        started = true

        val selected = availableCapabilities.filter { it.id in selectedIds && it.id !in previouslyAttemptedIds }
        val runtimeCaps = linkedSetOf<String>()
        val runtimePerms = linkedSetOf<String>()
        var queueHealth = false
        val specialQueue = mutableListOf<FirstLaunchQueueStep.SpecialSetting>()

        for (capability in selected) {
            when (capability.kind) {
                FirstLaunchCapabilityKind.RUNTIME -> {
                    val missing =
                        capability.runtimePermissions.filter {
                            snapshot.runtimeGranted[it] != true && it !in previouslyAttemptedIds
                        }
                    if (missing.isEmpty()) {
                        val allGranted = capability.runtimePermissions.all { snapshot.runtimeGranted[it] == true }
                        if (allGranted) {
                            outcomes[capability.id] = FirstLaunchStepResolution.GRANTED
                        }
                    } else {
                        runtimeCaps.add(capability.id)
                        runtimePerms.addAll(missing)
                    }
                }
                FirstLaunchCapabilityKind.HEALTH_CONNECT -> {
                    if (snapshot.healthAvailability != HealthConnectAvailability.Available) {
                        outcomes[capability.id] = FirstLaunchStepResolution.UNAVAILABLE
                        attempted.add(capability.id)
                    } else {
                        val missingHealth =
                            FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames - snapshot.healthGranted
                        if (missingHealth.isEmpty()) {
                            outcomes[capability.id] = FirstLaunchStepResolution.GRANTED
                        } else {
                            queueHealth = true
                        }
                    }
                }
                FirstLaunchCapabilityKind.SPECIAL_OS -> {
                    val destination = capability.specialDestination ?: continue
                    when (snapshot.specialStatuses[destination]) {
                        SystemPermissionStatus.GRANTED ->
                            outcomes[capability.id] = FirstLaunchStepResolution.GRANTED
                        SystemPermissionStatus.UNAVAILABLE_ON_DEVICE -> {
                            outcomes[capability.id] = FirstLaunchStepResolution.UNAVAILABLE
                            attempted.add(capability.id)
                        }
                        else ->
                            specialQueue.add(
                                FirstLaunchQueueStep.SpecialSetting(
                                    capability = capability,
                                    destination = destination,
                                ),
                            )
                    }
                }
            }
        }

        if (runtimePerms.isNotEmpty()) {
            steps.addLast(
                FirstLaunchQueueStep.RuntimeBatch(
                    capabilityIds = runtimeCaps,
                    permissions = runtimePerms.toList(),
                ),
            )
        }
        if (queueHealth) {
            val missingHealth =
                FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames - snapshot.healthGranted
            steps.addLast(FirstLaunchQueueStep.HealthConnectBatch(permissions = missingHealth))
        }
        specialQueue.forEach(steps::addLast)

        initialTotal = steps.size
        currentStep = steps.removeFirstOrNull()
        return currentStep
    }

    fun onRuntimeResult(
        results: Map<String, Boolean>,
        currentRuntimeGranted: Map<String, Boolean> = emptyMap(),
    ): FirstLaunchQueueStep? {
        val active = currentStep as? FirstLaunchQueueStep.RuntimeBatch ?: return currentStep
        attempted.addAll(active.capabilityIds)
        attempted.addAll(active.permissions)
        val mergedGranted = currentRuntimeGranted + results
        for (capabilityId in active.capabilityIds) {
            val capability = FirstLaunchSelectableCapability.entries.firstOrNull { it.id == capabilityId } ?: continue
            val grantedFlags = capability.runtimePermissions.map { mergedGranted[it] == true }
            outcomes[capabilityId] =
                when {
                    grantedFlags.all { it } -> FirstLaunchStepResolution.GRANTED
                    grantedFlags.any { it } -> FirstLaunchStepResolution.PARTIAL
                    else -> FirstLaunchStepResolution.DENIED
                }
        }
        return advance()
    }

    fun onHealthResult(
        grantedSet: Set<String>,
        requiredPermissions: Set<String>,
    ): FirstLaunchQueueStep? {
        val active = currentStep as? FirstLaunchQueueStep.HealthConnectBatch ?: return currentStep
        attempted.add(active.id)
        val grantedRequiredCount = requiredPermissions.count { it in grantedSet }
        outcomes[active.id] =
            when {
                requiredPermissions.isNotEmpty() && grantedRequiredCount == requiredPermissions.size ->
                    FirstLaunchStepResolution.GRANTED
                grantedRequiredCount > 0 -> FirstLaunchStepResolution.PARTIAL
                else -> FirstLaunchStepResolution.DENIED
            }
        return advance()
    }

    fun onSpecialReturn(status: SystemPermissionStatus): FirstLaunchQueueStep? {
        val active = currentStep as? FirstLaunchQueueStep.SpecialSetting ?: return currentStep
        attempted.add(active.id)
        outcomes[active.id] =
            when (status) {
                SystemPermissionStatus.GRANTED -> FirstLaunchStepResolution.GRANTED
                SystemPermissionStatus.UNAVAILABLE_ON_DEVICE -> FirstLaunchStepResolution.UNAVAILABLE
                SystemPermissionStatus.DENIED,
                SystemPermissionStatus.MANUAL_VERIFICATION_ONLY,
                -> FirstLaunchStepResolution.DENIED
            }
        return advance()
    }

    fun failCurrentStep(resolution: FirstLaunchStepResolution = FirstLaunchStepResolution.UNAVAILABLE): FirstLaunchQueueStep? {
        val active = currentStep ?: return null
        when (active) {
            is FirstLaunchQueueStep.RuntimeBatch -> {
                attempted.addAll(active.capabilityIds)
                attempted.addAll(active.permissions)
                active.capabilityIds.forEach { outcomes[it] = resolution }
            }
            is FirstLaunchQueueStep.HealthConnectBatch -> {
                attempted.add(active.id)
                outcomes[active.id] = resolution
            }
            is FirstLaunchQueueStep.SpecialSetting -> {
                attempted.add(active.id)
                outcomes[active.id] = resolution
            }
        }
        return advance()
    }

    fun skipCurrent(): FirstLaunchQueueStep? {
        val active = currentStep ?: return null
        when (active) {
            is FirstLaunchQueueStep.RuntimeBatch -> {
                attempted.addAll(active.capabilityIds)
                attempted.addAll(active.permissions)
                active.capabilityIds.forEach { outcomes[it] = FirstLaunchStepResolution.SKIPPED }
            }
            is FirstLaunchQueueStep.HealthConnectBatch -> {
                attempted.add(active.id)
                outcomes[active.id] = FirstLaunchStepResolution.SKIPPED
            }
            is FirstLaunchQueueStep.SpecialSetting -> {
                attempted.add(active.id)
                outcomes[active.id] = FirstLaunchStepResolution.SKIPPED
            }
        }
        return advance()
    }

    fun skipAll(): FirstLaunchQueueSummary {
        cancelledByUser = true
        while (currentStep != null) {
            skipCurrent()
        }
        return summary()
    }

    fun summary(): FirstLaunchQueueSummary {
        val grantedCount = outcomes.values.count { it == FirstLaunchStepResolution.GRANTED }
        val partialCount = outcomes.values.count { it == FirstLaunchStepResolution.PARTIAL }
        val deniedCount = outcomes.values.count { it == FirstLaunchStepResolution.DENIED }
        val skippedCount = outcomes.values.count { it == FirstLaunchStepResolution.SKIPPED }
        val unavailableCount = outcomes.values.count { it == FirstLaunchStepResolution.UNAVAILABLE }
        val parts =
            buildList {
                if (grantedCount > 0) add("已开启 $grantedCount 项")
                if (partialCount > 0) add("部分开启 $partialCount 项")
                if (deniedCount > 0) add("未开启 $deniedCount 项")
                if (skippedCount > 0) add("已跳过 $skippedCount 项")
                if (unavailableCount > 0) add("设备不支持 $unavailableCount 项")
            }
        val notice =
            when {
                cancelledByUser && parts.isEmpty() -> "已跳过本次授权，可随时在帮助中重新开启。"
                cancelledByUser -> "已跳过其余权限（${parts.joinToString("，")}），不影响进入应用。"
                parts.isEmpty() -> "所选权限均已就绪，可直接进入。"
                else -> "已完成本次设置：${parts.joinToString("，")}。未开启项不影响使用。"
            }
        return FirstLaunchQueueSummary(
            completed = isFinished,
            cancelledByUser = cancelledByUser,
            grantedCount = grantedCount,
            partialCount = partialCount,
            deniedCount = deniedCount,
            skippedCount = skippedCount,
            unavailableCount = unavailableCount,
            attemptedIds = attemptedIds,
            statusNoticeZh = notice,
        )
    }

    private fun advance(): FirstLaunchQueueStep? {
        currentStep = steps.removeFirstOrNull()
        return currentStep
    }
}

internal sealed interface FirstLaunchHealthAction {
    data object OpenSettings : FirstLaunchHealthAction

    data class RequestPermissions(
        val permissions: Set<String>,
    ) : FirstLaunchHealthAction
}

internal fun resolveHealthLaunchAction(
    availability: HealthConnectAvailability,
    pendingPermissions: Set<String>,
): FirstLaunchHealthAction =
    if (availability != HealthConnectAvailability.Available || pendingPermissions.isEmpty()) {
        FirstLaunchHealthAction.OpenSettings
    } else {
        FirstLaunchHealthAction.RequestPermissions(pendingPermissions)
    }

internal fun formatRuntimeRequestResultNoticeZh(
    results: Map<String, Boolean>,
    currentRuntimeGranted: Map<String, Boolean> = emptyMap(),
): String? {
    if (results.isEmpty()) return null
    val fullImagesGranted =
        results[Manifest.permission.READ_MEDIA_IMAGES]
            ?: (currentRuntimeGranted[Manifest.permission.READ_MEDIA_IMAGES] == true)
    val partialMediaGranted =
        results[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true && !fullImagesGranted
    val grantedCount = results.values.count { it }
    val deniedCount = results.values.count { !it }
    return when {
        partialMediaGranted && grantedCount == 1 && deniedCount <= 1 ->
            "已仅允许所选照片，未开放全部相册。"
        partialMediaGranted -> {
            val otherGranted = (grantedCount - 1).coerceAtLeast(0)
            val otherDenied =
                if (results.containsKey(Manifest.permission.READ_MEDIA_IMAGES)) {
                    (deniedCount - 1).coerceAtLeast(0)
                } else {
                    deniedCount
                }
            when {
                otherDenied == 0 -> "已允许所选照片及其他所选权限（未开放全部相册）。"
                otherGranted == 0 -> "已仅允许所选照片；另有 $otherDenied 项未开启。"
                else -> "已仅允许所选照片；另开启 $otherGranted 项，仍有 $otherDenied 项未开启。"
            }
        }
        deniedCount == 0 -> "已开启 $grantedCount 项常用权限。"
        grantedCount == 0 -> "未开启所选权限，可稍后再设或前往应用设置。"
        else -> "已开启 $grantedCount 项，另有 $deniedCount 项未开启。"
    }
}

/**
 * Pure lifecycle refresh tracker for the first-launch checklist.
 * Guarantees sticky initial `ON_RESUME` never triggers false return notices, never replays prompts,
 * and deduplicates refresh triggers when both router return callback and lifecycle observer fire.
 */
internal class FirstLaunchResumeRefreshState {
    var refreshCount: Int = 0
        private set

    var lastReturnNoticeZh: String? = null
        private set

    private var awaitingResumeAfterPause = false
    private var cycleId = 0L
    private var lastRefreshedCycleId = -1L

    fun onLifecycleEvent(
        event: Lifecycle.Event,
        coordinatorOutcome: SystemPermissionReturnOutcome? = null,
    ): Boolean =
        when (event) {
            Lifecycle.Event.ON_PAUSE -> {
                awaitingResumeAfterPause = true
                cycleId++
                false
            }
            Lifecycle.Event.ON_RESUME -> {
                val cameBackFromBackground = awaitingResumeAfterPause
                awaitingResumeAfterPause = false
                if (coordinatorOutcome != null) {
                    lastReturnNoticeZh = formatReturnNoticeZh(coordinatorOutcome)
                }
                if (!cameBackFromBackground && coordinatorOutcome == null) {
                    false
                } else if (lastRefreshedCycleId == cycleId) {
                    false
                } else {
                    lastRefreshedCycleId = cycleId
                    refreshCount++
                    true
                }
            }
            else -> false
        }

    fun clearNotice() {
        lastReturnNoticeZh = null
    }

    private fun formatReturnNoticeZh(outcome: SystemPermissionReturnOutcome): String =
        when (outcome) {
            is SystemPermissionReturnOutcome.GrantedNow ->
                "已检测到「${outcome.destination.titleZh}」已开启。"
            is SystemPermissionReturnOutcome.UnchangedGranted ->
                "「${outcome.destination.titleZh}」保持已开启。"
            is SystemPermissionReturnOutcome.RevokedNow ->
                "已检测到「${outcome.destination.titleZh}」被关闭。"
            is SystemPermissionReturnOutcome.StillDenied ->
                "「${outcome.destination.titleZh}」仍未开启，可稍后再设。"
            is SystemPermissionReturnOutcome.CompletedReturn ->
                "已返回并刷新「${outcome.destination.titleZh}」状态。"
        }
}
