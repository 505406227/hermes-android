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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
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
