package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun rememberProfileResumeRevision(): Int {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var revision by remember(lifecycle) { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        // Registering an observer replays ON_RESUME even when this page has only just opened.
        var paused = false
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) paused = true
                if (event == Lifecycle.Event.ON_RESUME && paused) {
                    paused = false
                    revision++
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return revision
}

private enum class AssistancePage { Home, Extract, Sharing }

@Composable
internal fun ProfileSettingsAssistance(
    profile: String?,
    onBack: () -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val account = DashboardSessions.get(context).account
    val resume = rememberProfileResumeRevision()
    val service = remember(context, resume) { PhoneAssist.isEnabled(context) }
    var policy by remember(account, resume) { mutableStateOf(PhoneAssist.policy(context)) }
    var page by rememberSaveable(account, profile) { mutableStateOf(AssistancePage.Home) }
    val signedIn = account?.api?.hasSession() == true
    DisposableEffect(account, resume, signedIn) {
        val prefs = account?.storage?.chatPreferences(context)
        val observer =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (PhoneAssistPolicy.affectsPolicy(key) && DashboardSessions.get(context).account === account) {
                    policy = PhoneAssist.policy(context)
                }
            }
        prefs?.registerOnSharedPreferenceChangeListener(observer)
        onDispose { prefs?.unregisterOnSharedPreferenceChangeListener(observer) }
    }

    fun change(update: (PhoneAssistPolicy) -> PhoneAssistPolicy) {
        if (account == null) return
        PhoneAssist.update(context, account, update)
        policy = PhoneAssist.policy(context)
    }

    val scroll = rememberScrollState()
    if (page == AssistancePage.Sharing) {
        ProfileSettingsLayout("日历、位置与提醒", { page = AssistancePage.Home }) { MobileSharingPanel(profile) }
        return
    }
    val guiding = PhoneAssistService.active?.guiding == true
    if (page == AssistancePage.Extract) {
        var requested by remember(account) { mutableStateOf<PageTask?>(null) }
        ProfileSettingsLayout("提取页面文字", { page = AssistancePage.Home }) {
            SettingsControlSection("带到聊天里") {
                if (guiding) {
                    Text(
                        "停止手机操作后可用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                PageActions(enabled = signedIn && !guiding) { action ->
                    if (policy.canRead) PhoneAssist.read(context, action) else requested = action
                }
            }
            SettingsControlSection("读取范围") {
                SettingsChoiceLine(
                    PhoneAssistPolicy.pageChoices,
                    policy.pages,
                    { if (it == 1) "当前屏" else "$it 屏" },
                    enabled = signedIn,
                ) { count -> change { it.copy(pages = count) } }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                ProfileSettingSwitch(
                    "用无障碍快捷按钮取字",
                    policy.canUseShortcut,
                    { shortcut -> change { it.copy(shortcut = shortcut && it.canRead) } },
                    enabled = signedIn && policy.canRead,
                    supporting = if (policy.canRead) "" else "需先开启「手动读取页面」",
                )
            }
            if (policy.canRead && !service) {
                ProfileSettingsRow("开启无障碍服务", iconRes = R.drawable.ic_settings) { PhoneAssist.openSettings(context) }
            }
        }
        requested?.let { action ->
            SettingsConfirmDialog(
                title = "允许读取页面？",
                impact = "由你选择应用，读完后先预览再放入草稿。",
                confirmLabel = "允许并继续",
                onConfirm = {
                    requested = null
                    change { it.withPageRead(true) }
                    if (policy.canRead) PhoneAssist.read(context, action)
                },
                onDismiss = { requested = null },
            )
        }
        return
    }
    ProfileSettingsLayout("自动化", onBack, scrollState = scroll) {
        val bot = profile ?: account?.api?.nativeGateway?.currentProfile
        if (account != null && bot != null && signedIn) {
            SettingsControlSection("操作手机") {
                if (guiding) {
                    GuideRunningRow()
                } else {
                    ProfileSettingsRow("允许操作手机", bot, iconRes = R.drawable.ic_phone_assist_page) {
                        PhoneAssist.guide(context, GuideSource(account, bot))
                    }
                }
            }
        }
        SettingsControlSection("手动操作") {
            ProfileSettingSwitch(
                "手动读取页面",
                policy.canRead,
                { read -> change { it.withPageRead(read) } },
                enabled = signedIn,
            )
            ProfileSettingSwitch(
                "手动填入回复",
                policy.canFill,
                { fill -> change { it.withManualFill(fill) } },
                enabled = signedIn,
            )
            if (policy.enabled && !service) {
                ProfileSettingsRow("开启无障碍服务", iconRes = R.drawable.ic_settings) { PhoneAssist.openSettings(context) }
            }
        }
        if (account != null && signedIn && bot != null) {
            key(account, bot) { PhoneFolderPanel(account, bot) }
        }
        SettingsSectionHeader("手动分享")
        SettingsSegmentedGroup {
            ProfileSettingsRow(
                "提取页面文字",
                "加入聊天草稿",
                iconRes = R.drawable.ic_phone_assist_page,
                enabled = signedIn,
                index = 0,
                count = 2,
            ) { page = AssistancePage.Extract }
            ProfileSettingsRow(
                "日历、位置与提醒",
                profile.orEmpty(),
                iconRes = R.drawable.ic_reply_calendar,
                index = 1,
                count = 2,
            ) { page = AssistancePage.Sharing }
        }
    }
}

// An old disabled account can retain true defaults. Enabling one capability must not reactivate the others.
internal fun PhoneAssistPolicy.withPageRead(allow: Boolean) =
    copy(enabled = allow || canFill, read = allow, fill = canFill, shortcut = allow && canUseShortcut)

internal fun PhoneAssistPolicy.withManualFill(allow: Boolean) =
    copy(enabled = allow || canRead, read = canRead, fill = allow, shortcut = canUseShortcut)

@Composable
internal fun PageActions(
    enabled: Boolean = true,
    select: (PageTask) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().hermesSegmentedCard(0, 1)) {
        PageTask.entries.forEach { task ->
            Column(
                Modifier.weight(1f).clickable(enabled = enabled, role = Role.Button) { select(task) }.padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val icon =
                    when (task) {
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
