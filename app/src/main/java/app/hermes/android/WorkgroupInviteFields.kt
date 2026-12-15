package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun String.workgroupInputLimit(limit: Int): String =
    if (codePointCount(0, length) > limit) substring(0, offsetByCodePoints(0, limit)) else this

private val singleLineBreaks = Regex("[\\n\\r\\t\\u2028\\u2029]+")

@Composable
internal fun WorkgroupTextInput(
    value: String,
    label: String,
    limit: Int,
    enabled: Boolean,
    singleLine: Boolean = false,
    minLines: Int = 1,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value,
        { input ->
            val text = (if (singleLine) singleLineBreaks.replace(input, " ") else input).workgroupInputLimit(limit)
            if (validWorkgroupText(text, limit, singleLine)) onChange(text)
        },
        Modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = if (singleLine) 1 else 6,
        label = { Text(label) },
    )
}

@Composable
internal fun WorkgroupMemberChoice(
    name: String,
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChoose: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(
                min = 50.dp,
            ).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChoose),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = if (enabled) LocalPalette.current.ink else LocalPalette.current.ink2)
            if (label != name) Text(name, color = LocalPalette.current.ink2, fontSize = 12.sp)
        }
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun WorkgroupInviteFields(
    proposal: WorkgroupProposal,
    editable: Boolean,
    onChange: (WorkgroupProposal) -> Unit,
) {
    var choosingStage by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkgroupTextInput(proposal.project, "项目名称", MAX_WORKGROUP_PROJECT, editable, singleLine = true) {
            onChange(proposal.copy(project = it))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text("项目阶段", color = LocalPalette.current.ink)
            Box {
                TextButton(onClick = { choosingStage = true }, enabled = editable) { Text(proposal.stage.label) }
                DropdownMenu(choosingStage, { choosingStage = false }) {
                    for (stage in WorkgroupStage.entries) {
                        DropdownMenuItem(text = { Text(stage.label) }, onClick = {
                            val templates = proposal.roles.isEmpty() || proposal.roles == workgroupStageRoles(proposal.stage)
                            onChange(proposal.copy(stage = stage, roles = if (templates) workgroupStageRoles(stage) else proposal.roles))
                            choosingStage = false
                        })
                    }
                }
            }
        }
        WorkgroupTextInput(proposal.brief, "交接议题", MAX_WORKGROUP_BRIEF, editable, minLines = 2) { onChange(proposal.copy(brief = it)) }
        if (proposal.handoff.isNotEmpty()) {
            WorkgroupTextInput(
                proposal.handoff,
                "交接单正文",
                MAX_HANDOFF_SHEET,
                editable,
                minLines = 3,
            ) { onChange(proposal.copy(handoff = it)) }
        }
    }
}
