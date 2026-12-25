package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileSettingsPrompts(
    preferences: BotProfilePreferences,
    chatContract: NativeChatContract? = null,
    profile: String? = null,
    owner: String? = null,
    onBack: () -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    key(owner, profile) {
        PromptPreferencesContent(preferences, chatContract, profile, owner.orEmpty(), onBack)
    }
}

@Composable
private fun PromptPreferencesContent(
    preferences: BotProfilePreferences,
    chatContract: NativeChatContract?,
    profile: String?,
    owner: String,
    onBack: () -> Unit,
) {
    val scroll = rememberScrollState()
    val drafts = rememberSaveableStateHolder()
    var value by remember(preferences, profile) { mutableStateOf(preferences.prompts(profile)) }
    var reading by rememberSaveable(preferences, profile) { mutableStateOf(false) }
    var custom by rememberSaveable(preferences, profile) { mutableStateOf(false) }
    var preview by rememberSaveable(preferences, profile) { mutableStateOf<PhonePreview?>(null) }
    var editing by rememberSaveable(preferences, profile) { mutableStateOf(false) }
    var assign by remember(preferences, profile) { mutableStateOf(false) }
    val previous = remember(preferences, profile) { preferences.prompts() }

    fun save(next: PhonePrompts) {
        if (value == next) return
        preferences.savePrompts(next, profile)
        value = next
    }
    if (reading) {
        ReadingPresetEditor(value = value, save = ::save, chatContract = chatContract, onBack = { reading = false })
        return
    }
    if (editing) {
        drafts.SaveableStateProvider("blocks") {
            PromptBlocksScreen(
                owner = owner,
                profile = profile,
                preferences = preferences,
                model = value,
                onSave = ::save,
                chatContract = chatContract,
                onBack = { editing = false },
            )
        }
        return
    }
    if (custom) {
        drafts.SaveableStateProvider("custom") {
            ProfileSettingsCustomPrompts(
                value,
                onBack = { custom = false },
                onSave = {
                    save(it)
                    drafts.removeState("custom")
                    custom = false
                },
            )
        }
        return
    }
    val customSummary =
        buildList {
            if (value.firstTurn.isNotBlank()) add("首轮")
            if (value.everyTurn.isNotBlank()) add("每轮")
        }.joinToString(" · ")
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    ProfileSettingsLayout("系统提示词", onBack, scrollState = scroll) {
        if (profile != null) {
            SettingsSectionHeader("@$profile")
        }
        if (chatContract == NativeChatContract.PlainDesktop) {
            Text(
                text = DESKTOP_PHONE_PROMPT_NOTICE,
                modifier = Modifier.padding(horizontal = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (profile != null && previous != PhonePrompts() && !preferences.hasPromptAssignment(profile)) {
            HermesButton("沿用旧版提示词", onClick = { assign = true }, style = HermesButtonStyle.Tonal)
        }
        SettingsSegmentedGroup {
            ProfileSettingsRow(
                title = "提示词区块",
                value = if (value.blocks.isEmpty()) "" else "${value.blocks.size} 个",
                iconRes = R.drawable.ic_edit,
                index = 0,
                count = 3,
            ) { editing = true }
            ProfileSettingsRow(
                title = "自定义提示词",
                value = customSummary,
                iconRes = R.drawable.ic_edit,
                index = 1,
                count = 3,
            ) { custom = true }
            ProfileSettingsRow(
                title = "预览发送内容",
                iconRes = R.drawable.ic_info,
                index = 2,
                count = 3,
            ) { preview = PhonePreview.FULL_FIRST }
        }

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

        Column(
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ProfileSettingSwitch(
                "新私聊首轮附加",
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
    }
    if (assign && profile != null && !preferences.hasPromptAssignment(profile)) {
        SettingsConfirmDialog(
            title = "将旧版提示词用于 @$profile？",
            confirmLabel = "使用",
            onConfirm = {
                assign = false
                if (!preferences.hasPromptAssignment(profile)) value = preferences.assignAccountPrompts(profile)
            },
            onDismiss = { assign = false },
            body = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "保留原文和开关，位置共享需重新开启，其他 Bot 不受影响。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (previous.firstTurn.isNotBlank()) Text(previous.firstTurn, maxLines = 4, style = MaterialTheme.typography.bodySmall)
                    if (previous.everyTurn.isNotBlank()) Text(previous.everyTurn, maxLines = 4, style = MaterialTheme.typography.bodySmall)
                }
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
