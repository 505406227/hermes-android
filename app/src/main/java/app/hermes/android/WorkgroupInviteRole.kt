package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkgroupInviteRole(
    role: WorkgroupRole,
    editable: Boolean,
    onChange: (WorkgroupRole) -> Unit,
    matchLabel: String?,
    canSelect: Boolean,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        WorkgroupTextInput(role.title, "职责名称", MAX_WORKGROUP_TITLE, editable, singleLine = true) { onChange(role.copy(title = it)) }
        WorkgroupTextInput(role.description, "职责", MAX_WORKGROUP_DESCRIPTION, editable) { onChange(role.copy(description = it)) }
        WorkgroupTextInput(role.soul, "工作说明", MAX_WORKGROUP_SOUL, editable, minLines = 3) { onChange(role.copy(soul = it)) }
        if (matchLabel != null) {
            Button(onClick = onSelect, enabled = editable && canSelect) { Text("选用现有 Bot · $matchLabel") }
        }
        TextButton(onClick = onRemove, enabled = editable) { Text("移除职责说明") }
    }
}
