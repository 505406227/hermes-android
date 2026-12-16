package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
    onBack: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf<ReadingPart?>(null) }
    val customized = value.readingOverrides.isNotEmpty() || value.readingDisabled.isNotEmpty()
    ProfileSettingsLayout(
        title = "手机阅读说明",
        onBack = onBack,
        action = {
            if (customized) {
                TextButton(onClick = { save(value.restoreReadingPreset()) }, modifier = Modifier.testTag("reading-reset")) {
                    Text("恢复预设")
                }
            }
        },
    ) {
        SettingsSegmentedGroup {
            for ((index, part) in ReadingPart.entries.withIndex()) {
                val enabled = part !in value.readingDisabled
                val open = expanded == part
                Column(
                    Modifier.fillMaxWidth().hermesSegmentedCard(index, ReadingPart.entries.size)
                        .padding(horizontal = 14.dp, vertical = 5.dp),
                ) {
                    ProfileSettingSwitch(
                        part.label, enabled, { save(value.toggleReadingPart(part, it)) },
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
                        OutlinedTextField(
                            value = value.readingPart(part),
                            onValueChange = { if (it.length <= ReadingTagLimit) save(value.withReadingPart(part, it)) },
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
}
