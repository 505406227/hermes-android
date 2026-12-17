package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileSettingsCustomPrompts(
    value: PhonePrompts,
    onBack: () -> Unit,
    onSave: (PhonePrompts) -> Unit,
) {
    var first by rememberSaveable(value.firstTurn, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(value.firstTurn, TextRange(value.firstTurn.length)))
    }
    var every by rememberSaveable(value.everyTurn, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(value.everyTurn, TextRange(value.everyTurn.length)))
    }
    var focused by remember { mutableStateOf<PromptPhase?>(null) }
    val focus = LocalFocusManager.current
    ProfileSettingsLayout(
        title = "自定义提示词",
        onBack = onBack,
        action = {
            focused?.let { phase ->
                PromptPicker("插入变量", listOf("时间", "时区"), { it }) { name ->
                    val token = "{{$name}}"
                    if (phase == PromptPhase.First) first = first.insertPromptValue(token)
                    else every = every.insertPromptValue(token)
                }
            }
            TextButton(
                onClick = {
                    focus.clearFocus()
                    onSave(value.copy(firstTurn = first.text, everyTurn = every.text))
                },
                enabled = first.text != value.firstTurn || every.text != value.everyTurn,
            ) { Text("保存") }
        },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = first,
                onValueChange = { first = it },
                modifier = Modifier.fillMaxWidth().onFocusChanged {
                    if (it.isFocused) focused = PromptPhase.First
                    else if (focused == PromptPhase.First) focused = null
                },
                label = { Text(if (value.firstEnabled) "首轮提示词" else "首轮提示词 · 已关闭") },
                minLines = 2,
                maxLines = 8,
                shape = MaterialTheme.shapes.medium,
            )
            OutlinedTextField(
                value = every,
                onValueChange = { every = it },
                modifier = Modifier.fillMaxWidth().onFocusChanged {
                    if (it.isFocused) focused = PromptPhase.Every
                    else if (focused == PromptPhase.Every) focused = null
                },
                label = { Text(if (value.everyEnabled) "每轮提示词" else "每轮提示词 · 已关闭") },
                minLines = 2,
                maxLines = 8,
                shape = MaterialTheme.shapes.medium,
            )
        }
    }
}
