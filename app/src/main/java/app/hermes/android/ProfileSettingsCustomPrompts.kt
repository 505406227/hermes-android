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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileSettingsCustomPrompts(
    value: PhonePrompts,
    onBack: () -> Unit,
    onSave: (PhonePrompts) -> Unit,
) {
    var first by rememberSaveable(value.firstTurn) { mutableStateOf(value.firstTurn) }
    var every by rememberSaveable(value.everyTurn) { mutableStateOf(value.everyTurn) }
    val focus = LocalFocusManager.current
    ProfileSettingsLayout(
        title = "自定义提示词",
        onBack = onBack,
        action = {
            TextButton(
                onClick = {
                    focus.clearFocus()
                    onSave(value.copy(firstTurn = first, everyTurn = every))
                },
                enabled = first != value.firstTurn || every != value.everyTurn,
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
                modifier = Modifier.fillMaxWidth(),
                label = { Text("首轮提示词") },
                supportingText = { Text("随「首轮附加」开关生效。") },
                minLines = 2,
                maxLines = 8,
                shape = MaterialTheme.shapes.medium,
            )
            OutlinedTextField(
                value = every,
                onValueChange = { every = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("每轮提示词") },
                supportingText = { Text("随「每轮附加」开关生效。") },
                minLines = 2,
                maxLines = 8,
                shape = MaterialTheme.shapes.medium,
            )
        }
        SettingsNoticeCard(
            text = "可用 {{时间}} 和 {{时区}} 插入发送时的值。",
            tone = HermesBadgeTone.Neutral,
        )
    }
}
