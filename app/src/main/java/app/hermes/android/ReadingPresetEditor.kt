package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Composable
internal fun ReadingPresetEditor(
    value: PhonePrompts,
    save: (PhonePrompts) -> Unit,
    chatContract: NativeChatContract? = null,
    onBack: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf<ReadingPart?>(null) }
    var preview by rememberSaveable { mutableStateOf(false) }
    var confirmReset by remember(value) { mutableStateOf(false) }
    val reading = remember(value, chatContract) { value.firstTurnReadingText(chatContract) }
    val customized = value.readingOverrides.isNotEmpty() || value.readingDisabled.isNotEmpty()
    ProfileSettingsLayout(
        title = "手机阅读说明",
        onBack = onBack,
        action = {
            if (customized) {
                TextButton(onClick = { confirmReset = true }, modifier = Modifier.testTag("reading-reset")) {
                    Text("恢复预设")
                }
            }
        },
    ) {
        if (reading == null) {
            SettingsNoticeCard(
                when {
                    chatContract == NativeChatContract.PlainDesktop -> DESKTOP_PHONE_PROMPT_NOTICE
                    !value.firstEnabled -> "要发送阅读说明，请先开启「新私聊首轮附加」。"
                    !value.mobileReading -> "「手机阅读说明」已关闭。修改会保留。"
                    value.readingTags.isEmpty() -> "请开启至少一项，并填写内容。"
                    else -> "自定义提示词已包含阅读说明。首轮不再重复附加。"
                },
            )
        } else {
            TextButton(
                onClick = { preview = !preview },
                modifier = Modifier.testTag("reading-preview"),
            ) {
                Text(if (preview) "收起首轮说明" else "预览新私聊首轮说明")
            }
            if (preview) {
                SelectionContainer {
                    Text(
                        reading,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("reading-preview-body"),
                    )
                }
            }
        }
        SettingsSegmentedGroup {
            for ((index, part) in ReadingPart.entries.withIndex()) {
                val enabled = part !in value.readingDisabled
                val open = expanded == part
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index, ReadingPart.entries.size)
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                ) {
                    ProfileSettingSwitch(
                        part.label,
                        enabled,
                        { save(value.toggleReadingPart(part, it)) },
                        accessory = {
                            HermesIconButton(
                                if (open) AppIconName.Check else AppIconName.Edit,
                                if (open) "完成编辑" else "编辑${part.label}",
                                onClick = { expanded = if (open) null else part },
                                modifier = Modifier.testTag("reading-edit-${part.name}"),
                                compact = true,
                            )
                        },
                    )
                    if (open) {
                        var overLimit by remember(part) { mutableStateOf(false) }
                        OutlinedTextField(
                            value = value.readingPart(part),
                            label = { Text(part.label) },
                            onValueChange = {
                                overLimit = it.length > ReadingTagLimit
                                if (!overLimit) save(value.withReadingPart(part, it))
                            },
                            isError = overLimit,
                            supportingText = {
                                when {
                                    overLimit -> Text("未保存这次输入。请缩短至 $ReadingTagLimit 字以内。")
                                    !enabled -> Text("已关闭。开启后使用这里的内容。")
                                    value.readingPart(part).isBlank() -> Text("留空会跳过这一项。")
                                    else -> Text("${value.readingPart(part).length} / $ReadingTagLimit")
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag("reading-tags"),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            shape = MaterialTheme.shapes.large,
                            minLines = 3,
                            maxLines = 8,
                        )
                    }
                }
            }
        }
    }
    if (customized && confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("恢复阅读预设？") },
            text = { Text("将清除各项修改，并开启所有阅读选项。其他提示词保持不变。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    expanded = null
                    save(value.restoreReadingPreset())
                }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
        )
    }
}
