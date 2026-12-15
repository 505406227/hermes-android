package app.hermes.android

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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

private enum class AssistancePage(
    val title: String,
) {
    Home("自动化"),
    Capabilities("能力管理"),
    Rules("执行策略"),
    Calendar("日历与位置共享"),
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
    var page by rememberSaveable(account, profile) { mutableStateOf(AssistancePage.Home) }
    val signedIn = account?.api?.hasSession() == true

    fun change(update: (PhoneAssistPolicy) -> PhoneAssistPolicy) {
        if (account == null) return
        PhoneAssist.update(context, account, update)
        policy = PhoneAssist.policy(context)
    }

    fun back() {
        when (page) {
            AssistancePage.Home -> onBack()
            AssistancePage.Calendar -> page = AssistancePage.Capabilities
            else -> page = AssistancePage.Home
        }
    }

    val screens = rememberSaveableStateHolder()
    screens.SaveableStateProvider(page.name) {
        ProfileSettingsLayout(page.title, ::back) {
            when (page) {
                AssistancePage.Home -> {
                    SettingsSegmentedGroup {
                        ProfileSettingsRow(
                            title = AssistancePage.Capabilities.title,
                            value = "读取页面、填入回复、日历与位置",
                            iconRes = R.drawable.ic_phone_assist_page,
                            index = 0,
                            count = 2,
                        ) { page = AssistancePage.Capabilities }
                        ProfileSettingsRow(
                            title = AssistancePage.Rules.title,
                            value = "单次协助 ${policy.minutes} 分钟 · 手动确认",
                            iconRes = R.drawable.ic_settings,
                            index = 1,
                            count = 2,
                        ) { page = AssistancePage.Rules }
                    }
                    if (policy.canRead && service) {
                        SettingsSectionHeader("手动协助")
                        ProfileSettingsRow(
                            title = "问 ${appDisplayName()} 当前页",
                            value = "选择应用，再点「读取本页」",
                            iconRes = R.drawable.ic_phone_assist_page,
                        ) { PhoneAssist.read(context) }
                    }
                }
                AssistancePage.Capabilities ->
                    AssistCapabilities(policy, signedIn, service, account, profile, ::change) {
                        page = AssistancePage.Calendar
                    }
                AssistancePage.Rules -> AssistRules(policy, signedIn, ::change)
                AssistancePage.Calendar -> MobileSharingPanel(profile)
            }
        }
    }
}

@Composable
private fun AssistCapabilities(
    policy: PhoneAssistPolicy,
    signedIn: Boolean,
    service: Boolean,
    account: DashboardAccount?,
    profile: String?,
    change: ((PhoneAssistPolicy) -> PhoneAssistPolicy) -> Unit,
    calendar: () -> Unit,
) {
    val context = LocalContext.current
    val calendarSummary =
        remember(account, profile) {
            if (account == null || profile == null) {
                "请先登录并选择 Bot"
            } else {
                val status =
                    if (MobileReceiptLog(context, account.storage, profile).hasPending) {
                        "上次回执待核对"
                    } else {
                        MobileRegistration(context, account.storage, profile, false).status ?: "前台逐次确认"
                    }
                "$profile · $status"
            }
        }
    SettingsSectionHeader("个人数据")
    ProfileSettingsRow(
        title = AssistancePage.Calendar.title,
        value = calendarSummary,
        iconRes = R.drawable.ic_reply_calendar,
        onClick = calendar,
    )
    SettingsControlSection("手动协助") {
        ProfileSettingSwitch(
            title = "允许此服务器使用跨应用协助",
            checked = policy.enabled,
            enabled = signedIn,
            supporting =
                account
                    ?.api
                    ?.origin
                    ?.host
                    ?.let { "$it · 每次由你选定应用" } ?: "请先登录",
            onCheckedChange = { enabled -> change { it.copy(enabled = enabled) } },
        )
    }
    ProfileSettingsRow(
        title = "系统无障碍服务",
        enabled = policy.enabled || service,
        iconRes = R.drawable.ic_settings,
        trailing = {
            HermesTonalBadge(
                text = if (service) "已启用" else "未启用",
                tone = if (service) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                tabular = false,
            )
        },
    ) { PhoneAssist.openSettings(context) }
    SettingsControlSection("屏幕感知") {
        ProfileSettingSwitch(
            title = "问当前页",
            checked = policy.canRead,
            enabled = policy.enabled,
            supporting = "在自动化页选择应用，预览文字后加入私聊草稿。",
            onCheckedChange = { read -> change { it.copy(read = read) } },
        )
    }
    SettingsControlSection("界面操作") {
        ProfileSettingSwitch(
            title = "填入回复",
            checked = policy.canFill,
            enabled = policy.enabled,
            supporting = "长按私聊回复选「填入其他应用」，再点「填入此处」。",
            onCheckedChange = { fill -> change { it.copy(fill = fill) } },
        )
    }
    Text(
        "应用管理、文件与媒体、设备与环境、系统交互暂未接入自动化。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp),
    )
}

@Composable
private fun AssistRules(
    policy: PhoneAssistPolicy,
    signedIn: Boolean,
    change: ((PhoneAssistPolicy) -> PhoneAssistPolicy) -> Unit,
) {
    SettingsControlSection("单次协助时限") {
        SettingsChoiceLine(listOf(1, 2, 3), policy.minutes, { "$it 分钟" }, enabled = signedIn) { limit ->
            change { it.copy(minutes = limit) }
        }
        Text(
            "从选择目标应用开始计时。锁屏、离开目标应用或超时后结束。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    SettingsControlSection("系统无障碍快捷按钮") {
        ProfileSettingSwitch(
            title = "允许快捷按钮读取当前页",
            checked = policy.canUseShortcut,
            enabled = policy.canRead,
            supporting = if (policy.canRead) "按下后先在本机预览，再选择私聊。" else "请先在能力管理中开启「问当前页」。",
            onCheckedChange = { shortcut -> change { it.copy(shortcut = shortcut) } },
        )
    }
    SettingsSectionHeader("确认与停止")
    SettingsSegmentedGroup {
        ProfileSettingsRow(
            title = "手动协助",
            value = "逐次点按读取或填入，不自动提交或重试。",
            iconRes = R.drawable.ic_phone_fill,
            index = 0,
            count = 2,
        )
        ProfileSettingsRow(
            title = "日历与位置",
            value = "仅在共享页前台监听，每次先确认。离开页面停止监听，远端权限需单独撤销。",
            iconRes = R.drawable.ic_reply_calendar,
            index = 1,
            count = 2,
        )
    }
}
