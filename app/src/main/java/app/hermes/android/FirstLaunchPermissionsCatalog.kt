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

internal fun firstLaunchReleaseUpdateNote(
    locale: HermesLocale,
    includeUnknownAppSources: Boolean,
): String =
    when {
        locale == HermesLocale.ZH_CN && includeUnknownAppSources ->
            "当前正式版额外声明「安装未知应用」，仅在检查到客户端更新时使用。"
        locale == HermesLocale.ZH_CN -> FIRST_LAUNCH_RELEASE_UPDATE_NOTE
        includeUnknownAppSources ->
            "This release build also declares \"Install unknown apps\", used only when installing client updates."
        else ->
            "Release builds request \"Install unknown apps\" separately when installing in-app updates."
    }

internal enum class FirstLaunchPermissionCategory(
    val titleZh: String,
    val summaryZh: String,
) {
    RUNTIME_BATCH("常用设备权限", "可一次弹窗申请，也可按功能分别开启或跳过。"),
    SPECIAL_OS_SETTINGS("系统专属授权页", "需前往 Android 系统设置页开启，返回后自动检测状态。"),
    HEALTH_CONNECT("Health Connect 健康数据", "读写运动、心率、睡眠、身体指标及后台或历史健康数据。"),
    INSTALL_TIME("安装时自动授予", "基础运行权限在安装时已自动获得，无需你手动操作。"),
    ;

    fun titleFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            titleZh
        } else {
            when (this) {
                RUNTIME_BATCH -> "Common device permissions"
                SPECIAL_OS_SETTINGS -> "Special Android settings"
                HEALTH_CONNECT -> "Health Connect data"
                INSTALL_TIME -> "Granted at install"
            }
        }

    fun summaryFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            summaryZh
        } else {
            when (this) {
                RUNTIME_BATCH -> "Request together in one prompt, or allow or skip per feature."
                SPECIAL_OS_SETTINGS -> "Open each Android settings page to enable. Status refreshes when you return."
                HEALTH_CONNECT -> "Read and write activity, heart rate, sleep, body metrics, and background or history data."
                INSTALL_TIME -> "Core permissions are granted automatically when installed. No action needed."
            }
        }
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
    NOTIFICATIONS(
        "notifications",
        "通知",
        "接收任务完成、审批与待处理追问通知（后台推送需另行开启）",
        FirstLaunchPermissionCategory.RUNTIME_BATCH,
    ),
    MICROPHONE("microphone", "麦克风", "用于语音输入和实时通话。使用 Hermes 转写时，录音会发给所选 Bot。", FirstLaunchPermissionCategory.RUNTIME_BATCH),
    SPECIAL_OVERLAY("special_overlay", "悬浮窗", "在聊天外部显示会话气泡与快捷悬浮入口", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    SPECIAL_EXACT_ALARM("special_exact_alarm", "闹钟与提醒", "按准确时间触发本地提醒和倒计时", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    SPECIAL_ALL_FILES("special_all_files", "所有文件访问", "访问你明确授权的共享存储目录和文件", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    SPECIAL_ACCESSIBILITY("special_accessibility", "无障碍服务", "在授权范围内辅助读取和操作屏幕", FirstLaunchPermissionCategory.SPECIAL_OS_SETTINGS),
    HEALTH_READ("health_read", "健康数据读取", "步数、心率、睡眠、运动与营养等 24 项", FirstLaunchPermissionCategory.HEALTH_CONNECT),
    HEALTH_WRITE("health_write", "健康数据写入", "体重、体脂率、营养、饮水与正念 5 项", FirstLaunchPermissionCategory.HEALTH_CONNECT),
    HEALTH_EXTENDED("health_extended", "健康历史与后台", "后台读取与超过 30 天的历史记录（2 项）", FirstLaunchPermissionCategory.HEALTH_CONNECT),
    INSTALL_BASE("install_base", "基础网络与后台运行", "联网、闹钟、唤醒与前台服务（9 项）", FirstLaunchPermissionCategory.INSTALL_TIME),
    ;

    fun titleFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            titleZh
        } else {
            when (this) {
                MEDIA -> "Photos & media"
                LOCATION -> "Location"
                CALENDAR -> "Calendar"
                CONTACTS -> "Contacts"
                NOTIFICATIONS -> "Notifications"
                MICROPHONE -> "Microphone"
                SPECIAL_OVERLAY -> "Display over other apps"
                SPECIAL_EXACT_ALARM -> "Alarms & reminders"
                SPECIAL_ALL_FILES -> "All files access"
                SPECIAL_ACCESSIBILITY -> "Accessibility service"
                HEALTH_READ -> "Health data (read)"
                HEALTH_WRITE -> "Health data (write)"
                HEALTH_EXTENDED -> "Health history & background"
                INSTALL_BASE -> "Core network & background"
            }
        }

    fun descriptionFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            descriptionZh
        } else {
            when (this) {
                MEDIA -> "Pick chat images or access selected photos"
                LOCATION -> "Get approximate or precise location on demand"
                CALENDAR -> "Read schedules and create events when allowed"
                CONTACTS -> "Look up contacts by keyword"
                NOTIFICATIONS -> "Receive task-finished, approval, and pending-question alerts (push when closed needs separate setup)"
                MICROPHONE -> "For dictation and live calls. Hermes sends your audio to the selected Bot for transcription."
                SPECIAL_OVERLAY -> "Show bubbles and floating controls outside chat"
                SPECIAL_EXACT_ALARM -> "Trigger local reminders and timers on time"
                SPECIAL_ALL_FILES -> "Access shared storage folders and files you authorize"
                SPECIAL_ACCESSIBILITY -> "Assist reading and operating the screen within your grants"
                HEALTH_READ -> "24 metrics including steps, heart rate, sleep, exercise, and nutrition"
                HEALTH_WRITE -> "5 records including weight, body fat, nutrition, hydration, and mindfulness"
                HEALTH_EXTENDED -> "Background reads and history older than 30 days (2 items)"
                INSTALL_BASE -> "Networking, alarms, wake lock, and foreground services (9 items)"
            }
        }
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
) {
    fun labelFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            labelZh
        } else {
            firstLaunchEntryLabelEn(id, permissionName, labelZh)
        }

    fun purposeFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            purposeZh
        } else {
            firstLaunchEntryPurposeEn(id, permissionName, category, purposeZh)
        }
}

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
    UNVERIFIED("待核实"),
    ;

    fun labelFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            labelZh
        } else {
            when (this) {
                GRANTED -> "Allowed"
                DENIED -> "Not allowed"
                SKIPPED -> "Skipped"
                INSTALL_TIME_AUTO -> "Automatic"
                UNAVAILABLE -> "Unavailable"
                MANUAL_CHECK -> "Pending check"
                UNVERIFIED -> if (locale == HermesLocale.AR) "لم يُتحقق بعد" else "Not checked"
            }
        }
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
    val healthSupport: HealthPermissionSupport = HealthPermissionSupport(),
    val healthCheckFailed: Boolean = false,
) {
    val grantsBotAccess: Boolean
        get() = false

    val supportedHealthPermissions: Set<String>
        get() = FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames.filterTo(linkedSetOf(), healthSupport::allows)

    val noHealthItemsOffered: Boolean
        get() = healthLoaded && !healthCheckFailed && healthSupport.unverified.isEmpty() && supportedHealthPermissions.isEmpty()

    fun withHealth(health: HealthConnectUiProbeState): FirstLaunchPermissionSnapshot =
        copy(
            healthAvailability = health.availability,
            healthGranted = health.grantedPermissions,
            healthLoaded = health.permissionsLoaded,
            healthSupport = health.support,
            healthCheckFailed = health.loadError != null,
        )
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
    val statusTextEn: String = statusTextZh,
) {
    fun statusTextFor(locale: HermesLocale): String = if (locale == HermesLocale.ZH_CN) statusTextZh else statusTextEn
}

@Immutable
internal data class FirstLaunchProgressSummary(
    val totalEntries: Int,
    val runtimeGrantedCount: Int,
    val runtimeTotalCount: Int,
    val specialGrantedCount: Int,
    val specialTotalCount: Int,
    val healthGrantedCount: Int,
    val healthTotalCount: Int,
    val healthProgressZh: String,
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
                purposeZh = "接收任务完成、审批与待处理追问通知（后台推送需另行开启）",
                category = FirstLaunchPermissionCategory.RUNTIME_BATCH,
                group = FirstLaunchPermissionGroup.NOTIFICATIONS,
                requiresUserAction = true,
            ),
            FirstLaunchPermissionEntry(
                id = "runtime.record_audio",
                permissionName = Manifest.permission.RECORD_AUDIO,
                labelZh = "麦克风录音",
                purposeZh = "用于语音输入和实时通话。使用 Hermes 转写时，录音会发给所选 Bot。",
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
        if (!snapshot.healthLoaded || snapshot.healthAvailability != HealthConnectAvailability.Available) return emptySet()
        return healthConnectEntries
            .filter {
                it.group.id !in snapshot.skippedGroupIds &&
                    it.permissionName !in snapshot.healthGranted &&
                    snapshot.healthSupport.allows(it.permissionName)
            }.mapTo(linkedSetOf(), FirstLaunchPermissionEntry::permissionName)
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
                    snapshot.healthCheckFailed -> FirstLaunchPermissionItemStatus.UNVERIFIED
                    !snapshot.healthLoaded -> FirstLaunchPermissionItemStatus.MANUAL_CHECK
                    snapshot.healthAvailability != HealthConnectAvailability.Available ->
                        if (entry.group.id in snapshot.skippedGroupIds) {
                            FirstLaunchPermissionItemStatus.SKIPPED
                        } else {
                            FirstLaunchPermissionItemStatus.UNAVAILABLE
                        }
                    entry.permissionName in snapshot.healthSupport.unavailable -> FirstLaunchPermissionItemStatus.UNAVAILABLE
                    entry.permissionName in snapshot.healthSupport.unverified -> FirstLaunchPermissionItemStatus.UNVERIFIED
                    entry.permissionName in snapshot.healthGranted -> FirstLaunchPermissionItemStatus.GRANTED
                    entry.group.id in snapshot.skippedGroupIds -> FirstLaunchPermissionItemStatus.SKIPPED
                    else -> FirstLaunchPermissionItemStatus.DENIED
                }
        }

    fun evaluateGroupSummary(
        group: FirstLaunchPermissionGroup,
        snapshot: FirstLaunchPermissionSnapshot,
    ): FirstLaunchGroupSummary {
        val listed = entriesForGroup(group)
        val health = group.category == FirstLaunchPermissionCategory.HEALTH_CONNECT
        val entries = if (health) listed.filter { snapshot.healthSupport.allows(it.permissionName) } else listed
        val notOffered = listed.count { it.permissionName in snapshot.healthSupport.unavailable }
        val unverified = listed.count { it.permissionName in snapshot.healthSupport.unverified }
        val grantedCount = entries.count { evaluateEntryStatus(it, snapshot) == FirstLaunchPermissionItemStatus.GRANTED }
        val skipped = group.id in snapshot.skippedGroupIds
        val partialMediaAccess =
            group == FirstLaunchPermissionGroup.MEDIA &&
                snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_IMAGES] != true &&
                snapshot.runtimeGranted[Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED] == true
        val unavailable =
            health &&
                snapshot.healthLoaded &&
                !snapshot.healthCheckFailed &&
                (snapshot.healthAvailability != HealthConnectAvailability.Available || notOffered == listed.size)
        val statusTextZh =
            when {
                group.category == FirstLaunchPermissionCategory.INSTALL_TIME -> "安装自带（${entries.size}）"
                health && snapshot.healthCheckFailed -> "待核实"
                !skipped && (notOffered > 0 || unverified > 0) ->
                    buildList {
                        if (entries.isNotEmpty()) add("已开启 $grantedCount/${entries.size}")
                        if (notOffered > 0) add("$notOffered 项设备未提供")
                        if (unverified > 0) add("$unverified 项待核实")
                    }.joinToString(" · ")
                entries.isNotEmpty() && grantedCount == entries.size -> "已开启"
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
        val statusTextEn =
            when {
                group.category == FirstLaunchPermissionCategory.INSTALL_TIME -> "Automatic (${entries.size})"
                health && snapshot.healthCheckFailed -> "Not checked"
                !skipped && (notOffered > 0 || unverified > 0) ->
                    buildList {
                        if (entries.isNotEmpty()) add("$grantedCount/${entries.size} allowed")
                        if (notOffered > 0) add("$notOffered unavailable")
                        if (unverified > 0) add("$unverified not checked")
                    }.joinToString(" · ")
                entries.isNotEmpty() && grantedCount == entries.size -> "Allowed"
                partialMediaAccess -> "Selected photos"
                skipped -> "Skipped"
                unavailable ->
                    if (snapshot.healthAvailability == HealthConnectAvailability.ProviderUpdateRequired) {
                        "Update Health Connect"
                    } else {
                        "Unavailable"
                    }
                group.category == FirstLaunchPermissionCategory.HEALTH_CONNECT && !snapshot.healthLoaded -> "Pending check"
                grantedCount > 0 -> "Allowed $grantedCount/${entries.size}"
                else -> "Not allowed"
            }
        return FirstLaunchGroupSummary(
            group = group,
            grantedCount = grantedCount,
            totalCount = entries.size,
            skipped = skipped,
            partialMediaAccess = partialMediaAccess,
            unavailable = unavailable,
            statusTextZh = statusTextZh,
            statusTextEn = statusTextEn,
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
        val supportedCount = snapshot.supportedHealthPermissions.size
        return FirstLaunchProgressSummary(
            totalEntries = allEntries.size,
            runtimeGrantedCount = runtimeGranted,
            runtimeTotalCount = runtimeBatchEntries.size,
            specialGrantedCount = specialGranted,
            specialTotalCount = specialOsEntries.size,
            healthGrantedCount = healthGranted,
            healthTotalCount = supportedCount,
            healthProgressZh =
                when {
                    supportedCount > 0 -> "$healthGranted/$supportedCount"
                    snapshot.noHealthItemsOffered -> "设备未提供"
                    else -> "待核实"
                },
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
            "READ_SKIN_TEMPERATURE" -> "手腕皮肤温度（读取）"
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
        summaryZh = "允许后，首个登录账号将自动开启任务完成与待处理审批/追问提醒（应用在线时提醒；退出后的推送需另行开启）",
        kind = FirstLaunchCapabilityKind.RUNTIME,
        runtimePermissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
        groupIds = setOf(FirstLaunchPermissionGroup.NOTIFICATIONS.id),
    ),
    MICROPHONE(
        id = "microphone",
        titleZh = "语音与麦克风",
        summaryZh = "用于语音输入和实时通话。使用 Hermes 转写时，录音会发给所选 Bot。",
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
    ;

    fun titleFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            titleZh
        } else {
            when (this) {
                NOTIFICATIONS -> "Notifications"
                MICROPHONE -> "Voice & microphone"
                MEDIA -> "Photos & media"
                LOCATION -> "Location"
                CALENDAR -> "Calendar"
                CONTACTS -> "Contacts"
                HEALTH_CONNECT -> "Health data"
                OVERLAY -> "Display over other apps"
                EXACT_ALARM -> "Alarms & reminders"
                ALL_FILES_ACCESS -> "All files access"
                ACCESSIBILITY -> "Accessibility service"
                UNKNOWN_APP_SOURCES -> "Install unknown apps"
            }
        }

    fun summaryFor(locale: HermesLocale): String =
        if (locale == HermesLocale.ZH_CN) {
            summaryZh
        } else {
            when (this) {
                NOTIFICATIONS ->
                    "If allowed, your first signed-in account turns on task-finished and pending approval/question alerts " +
                        "(while open; push when closed needs separate setup)"
                MICROPHONE -> "For dictation and live calls. Hermes sends your audio to the selected Bot for transcription."
                MEDIA -> "Pick chat images or allow selected photos"
                LOCATION -> "Get approximate or precise location on demand"
                CALENDAR -> "Read schedules and create events when allowed"
                CONTACTS -> "Look up contacts by keyword"
                HEALTH_CONNECT -> "Read and write Health Connect activity, sleep, and body metrics"
                OVERLAY -> "Show bubbles and floating controls outside chat"
                EXACT_ALARM -> "Trigger local reminders at exact times"
                ALL_FILES_ACCESS -> "Access shared storage folders you authorize"
                ACCESSIBILITY -> "Assist reading and operating the screen within your grants"
                UNKNOWN_APP_SOURCES -> "Install signature-verified official update packages"
            }
        }
}

private fun firstLaunchEntryLabelEn(
    id: String,
    permissionName: String,
    fallback: String,
): String =
    when (id) {
        "runtime.read_media_images" -> "Read photos"
        "runtime.read_media_visual_user_selected" -> "Selected photos only"
        "runtime.access_coarse_location" -> "Approximate location"
        "runtime.access_fine_location" -> "Precise location"
        "runtime.read_calendar" -> "Read calendar"
        "runtime.write_calendar" -> "Write calendar"
        "runtime.read_contacts" -> "Read contacts"
        "runtime.post_notifications" -> "Notifications"
        "runtime.record_audio" -> "Microphone"
        "special.overlay" -> "Display over other apps"
        "special.exact_alarm" -> "Alarms & reminders"
        "special.all_files_access" -> "All files access"
        "special.accessibility" -> "Accessibility service"
        "install.internet" -> "Internet access"
        "install.access_network_state" -> "Network status"
        "install.set_alarm" -> "Open system clock"
        "install.receive_boot_completed" -> "Restore reminders after restart"
        "install.wake_lock" -> "Brief wake lock"
        "install.foreground_service" -> "Foreground service"
        "install.foreground_service_data_sync" -> "Background data sync"
        "install.foreground_service_media_playback" -> "Live voice playback"
        "install.modify_audio_settings" -> "Audio routing"
        else ->
            if (id.startsWith("health.")) {
                healthPermissionLabelEn(permissionName)
            } else {
                fallback
            }
    }

private fun firstLaunchEntryPurposeEn(
    id: String,
    permissionName: String,
    category: FirstLaunchPermissionCategory,
    fallback: String,
): String =
    when (id) {
        "runtime.read_media_images" -> "Choose and read photos from your gallery"
        "runtime.read_media_visual_user_selected" -> "Access only the photos you pick"
        "runtime.access_coarse_location" -> "Get city or area location on demand"
        "runtime.access_fine_location" -> "Get exact location for lookups and reminders"
        "runtime.read_calendar" -> "View calendars and events on this device"
        "runtime.write_calendar" -> "Create calendar events when you allow it"
        "runtime.read_contacts" -> "Look up contacts by keyword"
        "runtime.post_notifications" ->
            "Receive task-finished, approval, and pending-question alerts (push when closed needs separate setup)"
        "runtime.record_audio" -> "For dictation and live calls. Hermes sends your audio to the selected Bot for transcription."
        "special.overlay" -> "Show chat bubbles and quick floating controls"
        "special.exact_alarm" -> "Trigger local reminders and timers on time"
        "special.all_files_access" -> "Access shared storage folders and files you authorize"
        "special.accessibility" -> "Assist reading and interacting with the screen within your grants"
        "install.internet" -> "Connect to Hermes servers, model providers, and web pages"
        "install.access_network_state" -> "Detect offline and recovery states accurately"
        "install.set_alarm" -> "Ask the system clock app to create alarms and timers"
        "install.receive_boot_completed" -> "Reschedule local reminders after device reboot"
        "install.wake_lock" -> "Keep reminders or sync tasks from stopping midway"
        "install.foreground_service" -> "Keep voice or sync running with a visible notification"
        "install.foreground_service_data_sync" -> "Support authorized background connector sync tasks"
        "install.foreground_service_media_playback" -> "Keep audio playback and live calls running smoothly"
        "install.modify_audio_settings" -> "Switch between earpiece, speaker, or headset during calls"
        else ->
            when {
                permissionName == HealthConnectPermissionCatalog.backgroundReadPermission ->
                    "Read health data in background tasks within your grants"
                permissionName == HealthConnectPermissionCatalog.historyReadPermission ->
                    "Read health history older than 30 days"
                category == FirstLaunchPermissionCategory.HEALTH_CONNECT &&
                    permissionName.substringAfterLast('.').startsWith("WRITE_") ->
                    "Write this health record to Health Connect"
                category == FirstLaunchPermissionCategory.HEALTH_CONNECT ->
                    "Read this health metric from Health Connect"
                else -> fallback
            }
    }

private fun healthPermissionLabelEn(permission: String): String =
    when (permission.substringAfterLast('.')) {
        "READ_STEPS" -> "Steps (read)"
        "READ_DISTANCE" -> "Distance (read)"
        "READ_EXERCISE" -> "Exercise (read)"
        "READ_FLOORS_CLIMBED" -> "Floors climbed (read)"
        "READ_ACTIVE_CALORIES_BURNED" -> "Active calories (read)"
        "READ_BASAL_METABOLIC_RATE" -> "Basal metabolic rate (read)"
        "READ_TOTAL_CALORIES_BURNED" -> "Total calories (read)"
        "READ_HEART_RATE" -> "Heart rate (read)"
        "READ_RESTING_HEART_RATE" -> "Resting heart rate (read)"
        "READ_HEART_RATE_VARIABILITY" -> "Heart rate variability (read)"
        "READ_VO2_MAX" -> "VO2 max (read)"
        "READ_RESPIRATORY_RATE" -> "Respiratory rate (read)"
        "READ_OXYGEN_SATURATION" -> "Oxygen saturation (read)"
        "READ_BLOOD_PRESSURE" -> "Blood pressure (read)"
        "READ_BLOOD_GLUCOSE" -> "Blood glucose (read)"
        "READ_SKIN_TEMPERATURE" -> "Wrist skin temperature (read)"
        "READ_WEIGHT" -> "Weight (read)"
        "READ_BODY_FAT" -> "Body fat (read)"
        "READ_LEAN_BODY_MASS" -> "Lean body mass (read)"
        "READ_HEIGHT" -> "Height (read)"
        "READ_SLEEP" -> "Sleep (read)"
        "READ_MINDFULNESS" -> "Mindfulness (read)"
        "READ_NUTRITION" -> "Nutrition (read)"
        "READ_HYDRATION" -> "Hydration (read)"
        "WRITE_WEIGHT" -> "Weight (write)"
        "WRITE_BODY_FAT" -> "Body fat (write)"
        "WRITE_NUTRITION" -> "Nutrition (write)"
        "WRITE_HYDRATION" -> "Hydration (write)"
        "WRITE_MINDFULNESS" -> "Mindfulness (write)"
        "READ_HEALTH_DATA_IN_BACKGROUND" -> "Background health read"
        "READ_HEALTH_DATA_HISTORY" -> "Health history (over 30 days)"
        else -> permission.substringAfterLast('.')
    }

internal fun firstLaunchSelectableCapabilities(includeUnknownAppSources: Boolean = false): List<FirstLaunchSelectableCapability> =
    FirstLaunchSelectableCapability.entries.filter {
        !it.requiresReleaseInstallPermission || includeUnknownAppSources
    }

internal sealed interface FirstLaunchQueueStep {
    val id: String
    val labelZh: String

    fun labelFor(locale: HermesLocale): String = labelZh

    data class RuntimeBatch(
        val capabilityIds: Set<String>,
        val permissions: List<String>,
    ) : FirstLaunchQueueStep {
        override val id: String = KIND_RUNTIME_BATCH
        override val labelZh: String = "常用设备权限"

        override fun labelFor(locale: HermesLocale): String = if (locale == HermesLocale.ZH_CN) labelZh else "Common device permissions"
    }

    data class HealthConnectBatch(
        val permissions: Set<String>,
    ) : FirstLaunchQueueStep {
        override val id: String = FirstLaunchSelectableCapability.HEALTH_CONNECT.id
        override val labelZh: String = FirstLaunchSelectableCapability.HEALTH_CONNECT.titleZh

        override fun labelFor(locale: HermesLocale): String = FirstLaunchSelectableCapability.HEALTH_CONNECT.titleFor(locale)
    }

    data class SpecialSetting(
        val capability: FirstLaunchSelectableCapability,
        val destination: SystemPermissionDestination,
    ) : FirstLaunchQueueStep {
        override val id: String = capability.id
        override val labelZh: String = capability.titleZh

        override fun labelFor(locale: HermesLocale): String = capability.titleFor(locale)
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
    UNVERIFIED,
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
    val statusNoticeEn: String = statusNoticeZh,
) {
    fun noticeFor(locale: HermesLocale): String = if (locale == HermesLocale.ZH_CN) statusNoticeZh else statusNoticeEn
}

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
    private var healthUnverified = false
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

    fun outcomeFor(capabilityId: String): FirstLaunchStepResolution? = outcomes[capabilityId]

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
            // Android cannot distinguish user-denied from process-killed mid-dialog, so interrupted steps count as attempted.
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
                        snapshot.healthCheckFailed -> FirstLaunchStepResolution.UNVERIFIED
                        snapshot.healthAvailability != HealthConnectAvailability.Available || snapshot.noHealthItemsOffered ->
                            FirstLaunchStepResolution.UNAVAILABLE
                        !snapshot.healthLoaded || snapshot.healthSupport.unverified.isNotEmpty() -> FirstLaunchStepResolution.UNVERIFIED
                        snapshot.supportedHealthPermissions.all { it in snapshot.healthGranted } -> FirstLaunchStepResolution.GRANTED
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
        var healthRequest = emptySet<String>()
        healthUnverified = snapshot.healthSupport.unverified.isNotEmpty()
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
                    when {
                        snapshot.healthCheckFailed ||
                            (!snapshot.healthLoaded && snapshot.healthAvailability == HealthConnectAvailability.Available) ->
                            outcomes[capability.id] = FirstLaunchStepResolution.UNVERIFIED
                        snapshot.healthAvailability != HealthConnectAvailability.Available || snapshot.noHealthItemsOffered -> {
                            outcomes[capability.id] = FirstLaunchStepResolution.UNAVAILABLE
                            attempted.add(capability.id)
                        }
                        else -> {
                            healthRequest = snapshot.supportedHealthPermissions - snapshot.healthGranted
                            if (healthRequest.isEmpty()) {
                                outcomes[capability.id] =
                                    if (snapshot.healthSupport.unverified.isEmpty()) {
                                        FirstLaunchStepResolution.GRANTED
                                    } else {
                                        FirstLaunchStepResolution.UNVERIFIED
                                    }
                            }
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
        if (healthRequest.isNotEmpty()) {
            steps.addLast(FirstLaunchQueueStep.HealthConnectBatch(permissions = healthRequest))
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
                    if (healthUnverified) FirstLaunchStepResolution.UNVERIFIED else FirstLaunchStepResolution.GRANTED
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
        val unverifiedCount = outcomes.values.count { it == FirstLaunchStepResolution.UNVERIFIED }
        val parts =
            buildList {
                if (grantedCount > 0) add("已开启 $grantedCount 项")
                if (partialCount > 0) add("部分开启 $partialCount 项")
                if (deniedCount > 0) add("未开启 $deniedCount 项")
                if (skippedCount > 0) add("已跳过 $skippedCount 项")
                if (unavailableCount > 0) add("设备不支持 $unavailableCount 项")
                if (unverifiedCount > 0) add("$unverifiedCount 项待核实")
            }
        val notice =
            when {
                cancelledByUser && parts.isEmpty() -> "已跳过本次授权，可随时在帮助中重新开启。"
                cancelledByUser -> "已跳过其余权限（${parts.joinToString("，")}），不影响进入应用。"
                parts.isEmpty() -> "所选权限均已就绪，可直接进入。"
                else -> "已完成本次设置：${parts.joinToString("，")}。未开启项不影响使用。"
            }
        val partsEn =
            buildList {
                if (grantedCount > 0) add("$grantedCount allowed")
                if (partialCount > 0) add("$partialCount partial")
                if (deniedCount > 0) add("$deniedCount not allowed")
                if (skippedCount > 0) add("$skippedCount skipped")
                if (unavailableCount > 0) add("$unavailableCount unavailable")
                if (unverifiedCount > 0) add("$unverifiedCount not checked")
            }
        val noticeEn =
            when {
                cancelledByUser && partsEn.isEmpty() -> "Skipped permission setup. You can enable them anytime in Help."
                cancelledByUser -> "Skipped remaining permissions (${partsEn.joinToString(", ")}). You can still enter the app."
                partsEn.isEmpty() -> "Selected permissions are already ready."
                else -> "Setup finished: ${partsEn.joinToString(", ")}. Disabled items do not block using the app."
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
            statusNoticeEn = noticeEn,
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
