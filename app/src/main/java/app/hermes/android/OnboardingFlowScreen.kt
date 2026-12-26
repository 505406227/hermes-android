package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A destination opened by the user. Reading any topic is independent of automatic cue settings. */
@Composable
internal fun OnboardingFlowScreen(
    store: OnboardingStore,
    activeBot: String?,
    availableBots: List<Pair<String, String>>,
    exampleIssue: String?,
    onUseExample: (String) -> String?,
    onSelectBot: (String) -> Boolean,
    onManageBot: () -> String?,
    onOpen: (ParityRoute) -> Unit,
    onSwitchServer: () -> Unit,
    onRefreshBots: suspend () -> Unit,
    onReadProgress: (suspend () -> String)?,
    onClose: () -> Unit,
    services: ServiceAvailability? = null,
    exampleDestination: ExampleDestination? = null,
) {
    val settings by store.state.collectAsState()
    var showTips by rememberSaveable { mutableStateOf(false) }
    var showNotes by rememberSaveable { mutableStateOf(false) }
    var showBots by rememberSaveable { mutableStateOf(false) }
    var problem by remember(activeBot, availableBots) { mutableStateOf<String?>(null) }
    var managementIssue by remember(exampleDestination) { mutableStateOf<String?>(null) }
    val dims = HermesDesign.dimens
    ProfileSettingsLayout(title = "使用指南", onBack = onClose) {
        Column(
            Modifier.fillMaxWidth().testTag("usage-help"),
            verticalArrangement = Arrangement.spacedBy(dims.spacing.sm),
        ) {
            GuideTopic(
                "开始第一次对话",
                "选好助手，写下想做的事。也可以先试用示例，检查草稿后再发送。",
            )
            InterfacePresetRow()
            if (activeBot == null || problem != null) {
                GuideReadAction(
                    services = services,
                    targets = services?.let { listOf(it.rest("/api/profiles"), it.rest("/api/profiles/active")) }.orEmpty(),
                    label = "刷新助手列表",
                    waiting = "正在刷新",
                    failure = "无法读取助手列表。请检查服务器连接。",
                    initial = if (activeBot == null) "尚未确认可用的助手。可以先查看操作提示。" else null,
                ) {
                    onRefreshBots()
                    problem = null
                    "已刷新。若没有可用的助手，请检查账号权限。"
                }
            }
            if (availableBots.isNotEmpty()) {
                ProfileSettingsRow(
                    title = if (showBots) "收起助手列表" else "选择助手开始对话",
                    supportingContent = { activeBot?.let { GuideBotDetail("当前为 $it") } },
                    showChevron = false,
                    onClick = { showBots = !showBots },
                )
                if (showBots) {
                    SettingsSegmentedGroup {
                        availableBots.forEachIndexed { index, (profile, label) ->
                            ProfileSettingsRow(
                                title = label,
                                supportingContent = { if (label != profile) GuideBotDetail(profile) },
                                index = index,
                                count = availableBots.size,
                                onClick = {
                                    if (!onSelectBot(profile)) problem = "该助手不可用。请刷新列表。"
                                },
                            )
                        }
                    }
                }
            }
            problem?.let { ContextualHelp(it, onDismiss = { problem = null }) }
            if (activeBot != null) {
                if (availableBots.isEmpty()) {
                    ContextualHelp("当前没有可对话的助手。请检查模型配置或账号权限。")
                } else {
                    GuideExamples(activeBot, exampleDestination, exampleIssue, onUseExample)
                }
                SettingsSectionHeader("连接和权限")
                SettingsSegmentedGroup {
                    ProfileSettingsRow("配置 AI 服务商与密钥", index = 0, count = 3) { onOpen(ParityRoute.Providers) }
                    ProfileSettingsRow("管理助手和默认模型", index = 1, count = 3) {
                        managementIssue = onManageBot()
                    }
                    ProfileSettingsRow("手机数据权限", index = 2, count = 3) { onOpen(ParityRoute.MobileGrants) }
                }
            }
            managementIssue?.let { issue ->
                val notice = remember { BringIntoViewRequester() }
                ContextualHelp(
                    issue,
                    modifier = Modifier.bringIntoViewRequester(notice),
                    textModifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    onDismiss = { managementIssue = null },
                )
                LaunchedEffect(issue) {
                    withFrameNanos { }
                    notice.bringIntoView()
                }
            }
            ProfileSettingsRow("切换运行方式或服务器", onClick = onSwitchServer)
            ProfileSettingsRow("选择主题", onClick = { onOpen(ParityRoute.ThemeGallery) })
        }

        SettingsControlSection("操作提示") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = dims.sizes.minTouchTarget)
                    .testTag("guide-enabled")
                    .toggleable(value = settings.hintsEnabled, role = Role.Switch, onValueChange = store::setHintsEnabled),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("连续尝试手势未完成时提示", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = settings.hintsEnabled,
                    onCheckedChange = null,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            }
            TextButton(onClick = { showTips = !showTips }) { Text(if (showTips) "收起操作提示" else "重看操作提示") }
            if (showTips) {
                QuickStartGuide()
                GuideTopic("标为已读", "拖动未读标记，出现对勾后松手。拖动总数会将全部标为已读。")
                GuideTopic("会话活动", "在支持侧栏的对话中向左滑过一半。可查看当前会话的任务或资料。")
                GuideTopic("发送前检查", "点附件按钮添加文件。发送前可移除附件，或修改草稿。")
                GuideTopic("执行审批", "先核对操作、设备和权限范围。若与预期不符，请拒绝。")
                GuideTopic("排队和编辑", "回复期间可以排队。发送前可以编辑或移除待发消息。")
                GuideTopic("群聊", "输入 @，再选择群聊中的助手。")
                GuideTopic("命令", "在输入框输入 /，查看当前会话支持的命令。")
            }
        }

        ProfileSettingsRow(
            title = if (showNotes) "收起版本说明" else "查看版本说明",
            value = "Hermes Android ${BuildConfig.VERSION_NAME}",
            showChevron = false,
            onClick = {
                showNotes = !showNotes
                if (showNotes) store.markWhatsNewSeen(BuildConfig.VERSION_CODE)
            },
        )
        if (showNotes) {
            GuideTopic("直接进入对话", "连接后可直接使用有权限的对话。操作提示可以随时关闭或重看。")
            GuideTopic("外观", "可以选择主题，单独调整明暗模式和阅读设置。")
        }
        if (onReadProgress != null) {
            GuideReadAction(
                services = services,
                targets = services?.let { listOf(it.socket("default"), it.rpc("onboarding.state", "default")) }.orEmpty(),
                label = "查看桌面端引导状态",
                waiting = "正在读取",
                failure = "无法读取桌面端引导状态。手机仍可使用。",
                read = onReadProgress,
            )
        }
    }
}

private class ExampleFailure(
    val idea: String,
    val message: String,
)

@Composable
private fun GuideBotDetail(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun GuideExamples(
    bot: String,
    destination: ExampleDestination?,
    issue: String?,
    onUseExample: (String) -> String?,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // A renamed Bot still owns the same draft. Two unrelated destinations can share a label.
    val owner = destination ?: bot
    var failure by remember(owner, issue) { mutableStateOf<ExampleFailure?>(null) }
    var applied by remember(owner) { mutableStateOf(false) }
    ProfileSettingsRow(
        title = if (expanded) "收起示例" else "试用对话示例",
        supportingContent = { GuideBotDetail("先加入 $bot 的当前草稿，由你发送。") },
        showChevron = false,
        onClick = { expanded = !expanded },
    )
    if (expanded) {
        if (issue != null) {
            ContextualHelp(issue)
        } else {
            OnboardingDefaults.starterIdeas.forEach { example ->
                SettingsControlSection(example.title) {
                    Text(example.prompt, style = MaterialTheme.typography.bodyMedium)
                    val actions = remember { BringIntoViewRequester() }
                    Column(
                        Modifier.fillMaxWidth().bringIntoViewRequester(actions),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val problem = failure?.takeIf { it.idea == example.id }
                        if (problem != null) {
                            // An identical error from an explicit retry is a new status for TalkBack.
                            key(problem) {
                                ContextualHelp(
                                    problem.message,
                                    textModifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    onDismiss = { failure = null },
                                )
                            }
                            LaunchedEffect(problem) {
                                withFrameNanos { }
                                actions.bringIntoView()
                            }
                        }
                        HermesButton(
                            text = "加入草稿",
                            modifier =
                                Modifier.testTag("use-example-${example.id}").semantics {
                                    contentDescription = "将「${example.title}」加入${bot}的草稿"
                                },
                            style = HermesButtonStyle.Tonal,
                            enabled = !applied,
                            onClick = {
                                if (!applied) {
                                    val message = onUseExample(example.prompt)
                                    applied = message == null
                                    failure = message?.let { ExampleFailure(example.id, it) }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideTopic(
    title: String,
    body: String,
) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun GuideReadAction(
    services: ServiceAvailability?,
    targets: List<ServiceTarget>,
    label: String,
    waiting: String,
    failure: String,
    initial: String? = null,
    read: suspend () -> String,
) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf(initial) }
    val states = if (services == null) emptyList() else targets.map { rememberServiceState(services, it) }
    val issue = states.firstNotNullOfOrNull { it.issue }
    val canRead = services == null || targets.all { services.shouldCheck(it, manual = true) }
    Column {
        val message = guidanceReadProblem(issue) ?: feedback
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        TextButton(
            enabled = !loading && canRead,
            onClick = {
                if (!loading && (services == null || targets.all { services.shouldCheck(it, manual = true) })) {
                    loading = true
                    scope.launch {
                        try {
                            feedback = read()
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            feedback = failure
                        } finally {
                            loading = false
                        }
                    }
                }
            },
        ) { Text(if (loading) waiting else label) }
    }
}

internal fun guidanceReadProblem(issue: ServiceIssue?): String? =
    when (issue) {
        null -> null
        ServiceIssue.OFFLINE -> "手机已离线。联网后可重新读取。"
        ServiceIssue.APP_RESTRICTED -> "此应用的网络访问受限。请检查系统联网设置。"
        ServiceIssue.CAPTIVE_PORTAL -> "请先完成网络登录。"
        ServiceIssue.DNS -> "找不到服务器。请检查地址或切换网络。"
        ServiceIssue.CONNECTION -> "无法连接。请检查服务器地址。"
        ServiceIssue.TLS -> "无法验证服务器证书。请联系管理员。"
        ServiceIssue.TIMEOUT -> "连接超时。请稍后重试。"
        ServiceIssue.INTERRUPTED -> "连接已中断。请重新读取。"
        ServiceIssue.AUTHENTICATION -> "登录已过期。请重新登录。"
        ServiceIssue.PERMISSION -> "当前账号无权查看。请联系管理员。"
        ServiceIssue.RATE_LIMITED -> "请求过多。请稍后重试。"
        ServiceIssue.GATEWAY_STOPPED -> "网关已停止。请先启动网关。"
        ServiceIssue.SERVER -> "服务器暂时无法响应。请稍后重试。"
        ServiceIssue.UNSUPPORTED -> "当前服务器不支持此项。请检查服务器版本。"
        ServiceIssue.REJECTED -> "服务器拒绝了请求。请检查当前账号。"
        ServiceIssue.INVALID_RESPONSE -> "无法读取服务器回复。请检查服务器版本。"
    }
