package app.hermes.android

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner

@Composable
internal fun rememberProfileResumeRevision(): Int {
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) revision++ }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    return revision
}

@Composable
internal fun ProfileSettingsAssistance(
    profile: String?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val account = DashboardSessions.get(context).account
    val resume = rememberProfileResumeRevision()
    val service = remember(context, resume) { PhoneAssist.isEnabled(context) }
    var policy by remember(account, resume) { mutableStateOf(PhoneAssist.policy(context)) }
    var calendar by rememberSaveable(account, profile) { mutableStateOf(false) }
    val signedIn = account?.api?.hasSession() == true

    fun change(update: (PhoneAssistPolicy) -> PhoneAssistPolicy) {
        if (account == null) return
        PhoneAssist.update(context, account, update)
        policy = PhoneAssist.policy(context)
    }

    if (calendar) {
        ProfileSettingsLayout("日历与位置", { calendar = false }) { MobileSharingPanel(profile) }
        return
    }
    ProfileSettingsLayout("自动化", onBack) {
        var requested by remember(account) { mutableStateOf<PageTask?>(null) }
        val guide = rememberGuideStart(account, profile ?: account?.api?.nativeGateway?.currentProfile)
        if (guide != null) ProfileSettingsRow("屏幕协助", "", iconRes = R.drawable.ic_sparkle, onClick = guide)
        PageActions(enabled = signedIn) { action ->
            if (policy.canRead) PhoneAssist.read(context, action) else requested = action
        }
        requested?.let { action ->
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { requested = null },
                title = { Text("允许读取页面？") },
                text = { Text("由你选择应用，读完后先预览。") },
                confirmButton = {
                    androidx.compose.material3.TextButton(onClick = {
                        requested = null
                        change { it.copy(enabled = true, read = true, fill = it.canFill, shortcut = it.canUseShortcut) }
                        if (policy.canRead) PhoneAssist.read(context, action)
                    }) { Text("允许并继续") }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { requested = null }) { Text("取消") }
                },
            )
        }
        SettingsControlSection("跨应用协助") {
            ProfileSettingSwitch(
                "允许协助", policy.enabled, { allow -> change { it.copy(enabled = allow) } },
                enabled = signedIn, supporting = if (signedIn) "" else "请先登录",
            )
            if (policy.enabled && !service) {
                ProfileSettingsRow("开启无障碍服务", "", iconRes = R.drawable.ic_settings) { PhoneAssist.openSettings(context) }
            }
            ProfileSettingSwitch("读取页面", policy.canRead, { read -> change { it.copy(read = read) } }, enabled = policy.enabled)
            ProfileSettingSwitch("填入其他应用", policy.canFill, { fill -> change { it.copy(fill = fill) } }, enabled = policy.enabled)
        }
        if (policy.canRead) {
            SettingsControlSection("连续翻页") {
                SettingsChoiceLine(PhoneAssistPolicy.pageChoices, policy.pages, { if (it == 1) "单屏" else "$it 屏" }) { count ->
                    change { it.copy(pages = count) }
                }
                ProfileSettingSwitch("系统快捷键读屏", policy.canUseShortcut, { shortcut -> change { it.copy(shortcut = shortcut) } })
            }
        }
        if (policy.enabled) {
            SettingsControlSection("单次协助时限") {
                SettingsChoiceLine(listOf(1, 2, 3), policy.minutes, { "$it 分钟" }) { limit ->
                    change { it.copy(minutes = limit) }
                }
            }
        }
        if (account != null && signedIn) {
            (profile ?: account.api.nativeGateway.currentProfile)?.let { bot ->
                key(account, bot) { PhoneFolderPanel(account, bot) }
            }
        }
        SettingsSectionHeader("个人数据")
        ProfileSettingsRow("日历与位置", profile.orEmpty(), iconRes = R.drawable.ic_reply_calendar) { calendar = true }
    }
}

@Composable
internal fun PageActions(enabled: Boolean = true, select: (PageTask) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().hermesSegmentedCard(0, 1)) {
        PageTask.entries.forEach { task ->
            Column(
                Modifier.weight(1f).clickable(enabled = enabled, role = Role.Button) { select(task) }.padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val icon = when (task) {
                    PageTask.Excerpt -> AppIconName.Doc
                    PageTask.Summary -> AppIconName.Sparkle
                    PageTask.Translate -> AppIconName.Translate
                    PageTask.Todo -> AppIconName.Check
                }
                AppIcon(icon, size = 24.dp, tint = if (enabled) scheme.primary else scheme.outline)
                Text(task.label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
