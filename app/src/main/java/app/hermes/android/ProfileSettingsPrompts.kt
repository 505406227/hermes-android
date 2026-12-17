package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileSettingsPrompts(
    preferences: BotProfilePreferences,
    chatContract: NativeChatContract? = null,
    profile: String? = null,
    onBack: () -> Unit,
) {
    var value by remember(preferences, profile) { mutableStateOf(preferences.prompts(profile)) }
    var reading by rememberSaveable(preferences, profile) { mutableStateOf(false) }
    var custom by rememberSaveable(preferences, profile) { mutableStateOf(false) }
    var preview by rememberSaveable(preferences, profile) { mutableStateOf<PhonePreview?>(null) }
    var editing by rememberSaveable(preferences, profile) { mutableStateOf(false) }
    var assign by remember(preferences, profile) { mutableStateOf(false) }
    val previous = remember(preferences, profile) { preferences.prompts() }

    fun save(next: PhonePrompts) {
        preferences.savePrompts(next, profile)
        value = next
    }
    if (reading) {
        ReadingPresetEditor(value = value, save = ::save, onBack = { reading = false })
        return
    }
    if (editing) {
        PromptBlocksScreen(
            profile = profile,
            preferences = preferences,
            model = value,
            onSave = ::save,
            chatContract = chatContract,
            onBack = { editing = false },
        )
        return
    }
    if (custom) {
        ProfileSettingsCustomPrompts(
            value,
            onBack = { custom = false },
            onSave = {
                save(it)
                custom = false
            },
        )
        return
    }
    val customSummary =
        buildList {
            if (value.firstTurn.isNotBlank()) add("已设首轮")
            if (value.everyTurn.isNotBlank()) add("已设每轮")
        }.joinToString(" · ").ifEmpty { "未设置" }
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    ProfileSettingsLayout("系统提示词", onBack) {
        if (profile != null) {
            SettingsSectionHeader("@$profile")
        }
        if (chatContract == NativeChatContract.PlainDesktop) {
            SettingsNoticeCard(DESKTOP_PHONE_PROMPT_NOTICE)
        }
        if (profile != null && previous != PhonePrompts() && !preferences.hasPromptAssignment(profile)) {
            SettingsNoticeCard("保留了旧版账号说明，尚未分配给此 Bot。")
            HermesButton("分配旧版说明", onClick = { assign = true }, style = HermesButtonStyle.Tonal)
        }
        SettingsSegmentedGroup {
            ProfileSettingsRow(
                title = "提示词区块",
                value = if (value.blocks.isEmpty()) "添加变量和条件" else "共 ${value.blocks.size} 个区块",
                iconRes = R.drawable.ic_edit,
                index = 0,
                count = 2,
            ) { editing = true }
            ProfileSettingsRow(
                title = "预览发送内容",
                value = "首次对话与每轮对话",
                iconRes = R.drawable.ic_info,
                index = 1,
                count = 2,
            ) { preview = PhonePreview.FULL_FIRST }
        }

        SettingsSectionHeader("每轮上下文")
        Column(
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ProfileSettingSwitch(
                "每轮附加",
                value.everyEnabled,
                { save(value.copy(everyEnabled = it)) },
                emphasis = true,
                onPreview = { preview = PhonePreview.EVERY },
            )
            HorizontalDivider(color = dividerColor)
            Column(Modifier.padding(start = 10.dp)) {
                ProfileSettingSwitch(
                    "时间",
                    value.time,
                    { save(value.copy(time = it)) },
                    enabled = value.everyEnabled,
                    onPreview = { preview = PhonePreview.TIME },
                )
                ProfileSettingSwitch(
                    "时区",
                    value.timeZone,
                    { save(value.copy(timeZone = it)) },
                    enabled = value.everyEnabled,
                    onPreview = { preview = PhonePreview.TIME_ZONE },
                )
                ProfileSettingsLocation(value, ::save, { preview = PhonePreview.LOCATION }, chatContract != NativeChatContract.PlainDesktop)
                ProfileSettingSwitch(
                    "手机状态",
                    value.deviceState,
                    { save(value.copy(deviceState = it)) },
                    enabled = value.everyEnabled,
                    onPreview = { preview = PhonePreview.DEVICE },
                )
            }
        }

        SettingsSectionHeader("新私聊首轮")
        Column(
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ProfileSettingSwitch(
                "首轮附加",
                value.firstEnabled,
                { save(value.copy(firstEnabled = it)) },
                emphasis = true,
                onPreview = { preview = PhonePreview.FIRST },
            )
            HorizontalDivider(color = dividerColor)
            Column(Modifier.padding(start = 10.dp)) {
                ProfileSettingSwitch(
                    "手机阅读说明",
                    value.mobileReading,
                    { save(value.copy(mobileReading = it)) },
                    enabled = value.firstEnabled,
                    accessory = {
                        HermesIconButton(
                            AppIconName.Edit,
                            "编辑手机阅读说明",
                            onClick = { reading = true },
                            compact = true,
                        )
                    },
                )
                ProfileSettingSwitch(
                    "界面语言",
                    value.language,
                    { save(value.copy(language = it)) },
                    enabled = value.firstEnabled,
                    onPreview = { preview = PhonePreview.LANGUAGE },
                )
            }
        }

        SettingsSectionHeader("自定义")
        SettingsSegmentedGroup {
            ProfileSettingsRow(
                title = "自定义提示词",
                value = customSummary,
                iconRes = R.drawable.ic_edit,
                index = 0,
                count = 1,
            ) { custom = true }
        }
    }
    if (assign && profile != null && !preferences.hasPromptAssignment(profile)) {
        AlertDialog(
            onDismissRequest = { assign = false },
            title = { Text("把旧版说明分配给 @$profile？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("保留旧版原文及开关，位置共享需重新开启。其他 Bot 不受影响。")
                    if (previous.firstTurn.isNotBlank()) Text(previous.firstTurn, maxLines = 5)
                    if (previous.everyTurn.isNotBlank()) Text(previous.everyTurn, maxLines = 5)
                }
            },
            dismissButton = { TextButton(onClick = { assign = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    assign = false
                    if (!preferences.hasPromptAssignment(profile)) value = preferences.assignAccountPrompts(profile)
                }) { Text("分配给当前 Bot") }
            },
        )
    }
    preview?.let {
        ProfileSettingsPromptPreview(
            item = it,
            value = value,
            chatContract = chatContract,
            onClose = { preview = null },
        )
    }
}
