package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun WorkgroupInviteForm(
    p: Palette,
    proposal: WorkgroupProposal,
    roster: List<String>,
    selected: List<String>,
    label: (String) -> String,
    editable: Boolean,
    known: List<String>,
    feedback: String?,
    scroll: LazyListState,
    onChange: (WorkgroupProposal) -> Unit,
    materials: @Composable () -> Unit,
    onEditRole: (Int) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.testTag("workgroup-invite-form"),
        state = scroll,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item { WorkgroupInviteFields(proposal, editable, onChange) }
        item { materials() }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider(color = p.line)
                Text("群成员 · ${selected.size}/6", color = p.ink, fontWeight = FontWeight.SemiBold)
                val status =
                    when {
                        !feedback.isNullOrBlank() -> feedback
                        roster.isEmpty() -> "暂未取得可邀请的 Bot。可先编辑草稿，再刷新名单。"
                        roster.size == 1 -> "当前只有「${label(roster.first())}」可邀请，建群至少需要 2 位 Bot。"
                        else -> null
                    }
                if (status != null) Text(status, color = p.ink2, fontSize = 13.sp)
                val missing = proposal.members.filterNot(roster::contains)
                if (missing.isNotEmpty()) Text("暂不可选 · " + missing.joinToString("、"), color = p.ink2, fontSize = 13.sp)
            }
        }
        items(roster, key = { "seat:$it" }) { id ->
            val checked = id in selected
            WorkgroupMemberChoice(id, label(id), checked, editable && (checked || selected.size < 6)) {
                onChange(proposal.copy(members = chooseWorkgroupMember(selected, id, it)))
            }
        }
        if (proposal.roles.isNotEmpty()) {
            item {
                HorizontalDivider(color = p.line)
                Text("会议职责说明", color = p.ink, fontWeight = FontWeight.SemiBold)
            }
        }
        itemsIndexed(proposal.roles) { index, role ->
            val match = workgroupRoleMatch(role, roster, known, label)
            val detail =
                when {
                    match == null -> role.description.ifBlank { "编辑职责说明" }
                    match.id in selected -> "已选 · " + label(match.id)
                    match.seat == true -> "可选用现有 Bot · " + label(match.id)
                    match.seat == false -> "已有 Bot，当前没有可邀请的群席"
                    else -> "已有 Bot，群席待核对"
                }
            ProfileSettingsRow(role.title.ifBlank { role.id.ifBlank { "职责说明" } }, detail, editable) { onEditRole(index) }
        }
        if (editable && proposal.roles.size < MAX_WORKGROUP_MEMBERS) {
            val available = workgroupStageRoles(proposal.stage).filter { option -> proposal.roles.none { it.id == option.id } }
            if (available.isNotEmpty()) {
                item {
                    var open by remember(proposal.stage) { mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { open = true }) { Text("添加职责说明") }
                        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            for (option in available) {
                                DropdownMenuItem(text = { Text(option.title) }, onClick = {
                                    open = false
                                    onChange(proposal.copy(roles = proposal.roles + option))
                                    onEditRole(proposal.roles.size)
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}
