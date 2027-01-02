package app.hermes.android

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit

private fun canPostNotifications(context: Context) =
    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

/** Checking the settings page must not create a channel or trigger a permission prompt. */
internal fun notificationAvailable(
    context: Context,
    channel: String,
): Boolean {
    if (!canPostNotifications(context)) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
}

private fun notificationSettingsIntent(
    context: Context,
    channel: String,
): Intent {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channelOnly =
        canPostNotifications(context) &&
            manager?.areNotificationsEnabled() == true &&
            manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE
    return if (channelOnly) {
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
    } else {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
}

private fun appDetails(context: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

internal fun openNotificationSettings(
    context: Context,
    channel: String,
) {
    try {
        context.startActivity(
            notificationSettingsIntent(context, channel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (_: Exception) {
        try {
            context.startActivity(appDetails(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            // No activity available to open system settings.
        }
    }
}

/** Shared system consent. Each feature still requires a separate explicit opt-in. */
@Composable
internal fun rememberNotificationRequest(
    channel: String,
    onReady: (Boolean) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val complete by rememberUpdatedState(onReady)
    val settings =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            complete(notificationAvailable(context, channel))
        }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            complete(allowed && notificationAvailable(context, channel))
        }
    return {
        val prefs = context.getSharedPreferences("notification_permission", Context.MODE_PRIVATE)
        when {
            notificationAvailable(context, channel) -> complete(true)
            !canPostNotifications(context) && !prefs.getBoolean("requested", false) -> {
                prefs.edit { putBoolean("requested", true) }
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            else -> {
                runCatching { settings.launch(notificationSettingsIntent(context, channel)) }
                    .recoverCatching { settings.launch(appDetails(context)) }
                    .onFailure { complete(false) }
            }
        }
    }
}

@Composable
internal fun ResultReminderSettings(
    profile: String? = null,
    profiles: List<String> = emptyList(),
    keepAwakeController: KeepAwakeController? = null,
    keepAwakePolicyStore: KeepAwakePolicyStore? = null,
    isLocalPhoneServer: Boolean = false,
) {
    val context = LocalContext.current
    val account = DashboardSessions.get(context).account ?: return
    if (!account.api.hasSession()) return
    key(account) {
        val store = remember(account) { ResultInboxStore.get(context, account.storage.key) }
        val state by store.state.collectAsState()
        val resume = rememberProfileResumeRevision()
        val available =
            remember(resume, state.notificationsEnabled) {
                !state.notificationsEnabled || notificationAvailable(context, ResultReminders.CHANNEL)
            }
        var failed by remember { mutableStateOf(false) }

        fun save(enabled: Boolean) {
            if (DashboardSessions.get(context).account === account && account.api.hasSession()) {
                failed = !store.setNotificationsEnabled(account.reminderOwner, enabled)
            }
        }
        val request =
            rememberNotificationRequest(ResultReminders.CHANNEL) { granted ->
                if (granted) save(true)
            }
        ResultReminderSwitch(state.notificationsEnabled, available, failed, request) { save(false) }
        if (state.noticeWriteFailed) {
            SettingsNoticeCard("任务通知状态未能保存，请检查手机存储。", tone = HermesBadgeTone.Warning)
        }
        PromptReminderSettings(account)
        LiveProgressNotificationSettings()
        KeepAwakeSettings(
            controller = keepAwakeController,
            policyStore = keepAwakePolicyStore,
            isLocalPhoneServer = isLocalPhoneServer,
        )
        RelaySettings(account, profile, profiles)
    }
}

@Composable
internal fun ResultReminderSwitch(
    enabled: Boolean,
    available: Boolean,
    failed: Boolean,
    request: () -> Unit,
    disable: () -> Unit,
) {
    SettingsControlSection("通知") {
        val blocked = enabled && !available
        ProfileSettingSwitch(
            "任务完成时提醒",
            enabled,
            onCheckedChange = { if (it) request() else disable() },
            supporting =
                when {
                    failed -> "未能保存，请重试"
                    blocked -> "系统已关闭通知"
                    else -> ""
                },
            accessory =
                if (blocked) {
                    { TextButton(onClick = request) { Text("去开启") } }
                } else {
                    null
                },
        )
    }
}

internal enum class LiveProgressChannelState {
    APP_NOTIFICATIONS_OFF,
    CHANNEL_MUTED,
    CHANNEL_NOT_CREATED,
    ENABLED,
}

/** Checking the settings page must not create the channel or trigger a permission prompt. */
internal fun readLiveProgressChannelState(context: Context): LiveProgressChannelState {
    if (!canPostNotifications(context)) return LiveProgressChannelState.APP_NOTIFICATIONS_OFF
    val manager =
        context.getSystemService(NotificationManager::class.java)
            ?: return LiveProgressChannelState.APP_NOTIFICATIONS_OFF
    if (!manager.areNotificationsEnabled()) return LiveProgressChannelState.APP_NOTIFICATIONS_OFF
    val channel =
        manager.getNotificationChannel(AgentProgressNotificationPublisher.CHANNEL_ID)
            ?: return LiveProgressChannelState.CHANNEL_NOT_CREATED
    return if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
        LiveProgressChannelState.CHANNEL_MUTED
    } else {
        LiveProgressChannelState.ENABLED
    }
}

private fun liveProgressEffectiveLocale(locale: HermesLocale): HermesLocale =
    when (locale) {
        HermesLocale.SYSTEM, HermesLocale.ZH_CN -> HermesLocale.ZH_CN
        HermesLocale.AR -> HermesLocale.AR
        else -> HermesLocale.EN
    }

@Composable
internal fun LiveProgressNotificationSettings(locale: HermesLocale = LocalHermesLocale.current) {
    val context = LocalContext.current
    val resume = rememberProfileResumeRevision()
    var launchFailed by remember { mutableStateOf(false) }
    var channelState by remember(context) { mutableStateOf(readLiveProgressChannelState(context)) }
    val appNotifRequest = remember { SystemPermissionRequest(SystemPermissionDestination.APP_NOTIFICATIONS) }
    val channelRequest =
        remember {
            SystemPermissionRequest(
                destination = SystemPermissionDestination.NOTIFICATION_CHANNEL,
                channelId = AgentProgressNotificationPublisher.CHANNEL_ID,
            )
        }
    val permissionRouter =
        rememberSystemPermissionRouter(
            watchedRequests = listOf(appNotifRequest, channelRequest),
            onReturnOutcome = {
                channelState = readLiveProgressChannelState(context)
            },
        )
    LaunchedEffect(resume, context) {
        channelState = readLiveProgressChannelState(context)
    }
    LiveProgressNotificationRow(
        state = channelState,
        locale = locale,
        launchFailed = launchFailed,
        onClick = {
            launchFailed = false
            val current = readLiveProgressChannelState(context)
            channelState = current
            AgentProgressNotificationPublisher(context).ensureChannel(locale)
            val target =
                if (current == LiveProgressChannelState.APP_NOTIFICATIONS_OFF) {
                    appNotifRequest
                } else {
                    channelRequest
                }
            launchFailed = permissionRouter.launch(target) is SystemPermissionLaunchResult.Failed
        },
    )
}

@Composable
internal fun LiveProgressNotificationRow(
    state: LiveProgressChannelState,
    locale: HermesLocale,
    launchFailed: Boolean,
    onClick: () -> Unit,
) {
    val eff = liveProgressEffectiveLocale(locale)
    val sectionTitle =
        when (eff) {
            HermesLocale.ZH_CN -> "实时进度通知"
            HermesLocale.AR -> "إشعارات التقدم المباشر"
            else -> "Live progress notifications"
        }
    val rowTitle =
        when (eff) {
            HermesLocale.ZH_CN -> "任务实时进度渠道"
            HermesLocale.AR -> "قناة التقدم المباشر للمهام"
            else -> "Live progress notification channel"
        }
    val statusText =
        when (state) {
            LiveProgressChannelState.ENABLED ->
                when (eff) {
                    HermesLocale.ZH_CN -> "已开启"
                    HermesLocale.AR -> "مفعّل"
                    else -> "On"
                }
            LiveProgressChannelState.CHANNEL_NOT_CREATED ->
                when (eff) {
                    HermesLocale.ZH_CN -> "已就绪"
                    HermesLocale.AR -> "جاهز"
                    else -> "Ready"
                }
            LiveProgressChannelState.CHANNEL_MUTED ->
                when (eff) {
                    HermesLocale.ZH_CN -> "渠道已关闭"
                    HermesLocale.AR -> "القناة متوقفة"
                    else -> "Channel off"
                }
            LiveProgressChannelState.APP_NOTIFICATIONS_OFF ->
                when (eff) {
                    HermesLocale.ZH_CN -> "系统已关闭通知"
                    HermesLocale.AR -> "متوقفة في النظام"
                    else -> "Off in system settings"
                }
        }
    val summaryText =
        when (eff) {
            HermesLocale.ZH_CN -> "显示运行中任务的阶段与工具计数，与任务完成提醒和审批/追问通知分开管理。"
            HermesLocale.AR -> "يعرض مراحل المهام النشطة وعدد الأدوات بشكل منفصل عن تنبيهات الإنجاز والموافقات."
            else -> "Shows active task stages and tool counts separately from completed-task and approval alerts."
        }
    val actionHint =
        when (state) {
            LiveProgressChannelState.APP_NOTIFICATIONS_OFF ->
                when (eff) {
                    HermesLocale.ZH_CN -> "点按前往系统应用通知设置开启。"
                    HermesLocale.AR -> "انقر لفتح إعدادات إشعارات التطبيق في النظام."
                    else -> "Tap to turn on app notifications in system settings."
                }
            else ->
                when (eff) {
                    HermesLocale.ZH_CN -> "点按调整提醒级别、静音或状态栏显示方式。"
                    HermesLocale.AR -> "انقر لضبط مستوى التنبيه أو الكتم أو العرض في شريط الحالة."
                    else -> "Tap to adjust alerts, sound, or status bar display."
                }
        }
    val errorText =
        when (eff) {
            HermesLocale.ZH_CN -> "未能打开系统通知设置，请在系统设置 > 应用 > Hermes > 通知中调整。"
            HermesLocale.AR -> "تعذّر فتح إعدادات إشعارات النظام. اضبطها من إعدادات النظام > التطبيقات > Hermes > الإشعارات."
            else -> "Could not open system notification settings. Adjust it in System Settings > Apps > Hermes > Notifications."
        }
    SettingsSectionHeader(sectionTitle)
    SettingsSegmentedGroup {
        ProfileSettingsRow(
            title = rowTitle,
            value = statusText,
            index = 0,
            count = 1,
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (eff == HermesLocale.ZH_CN) "$summaryText$actionHint" else "$summaryText $actionHint",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (launchFailed) {
                        Text(
                            text = errorText,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            onClick = onClick,
        )
    }
}
