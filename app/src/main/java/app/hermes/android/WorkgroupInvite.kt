package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

@Composable
internal fun WorkgroupInvite(
    p: Palette,
    proposal: WorkgroupProposal,
    roster: List<String>,
    label: (String) -> String,
    known: List<String>,
    host: String?,
    editable: Boolean,
    hostAllowed: Boolean,
    refreshing: Boolean,
    error: String?,
    refresh: () -> Unit,
    onChange: (WorkgroupProposal) -> Unit,
    onDone: (WorkgroupProposal) -> Unit,
    onBack: () -> Unit,
    materials: @Composable () -> Unit,
) {
    var index by rememberSaveable { mutableIntStateOf(-1) }
    var feedback by remember(index) { mutableStateOf<String?>(null) }
    val scroll = rememberLazyListState()
    val role = proposal.roles.getOrNull(index)
    val selected = proposal.members.distinct().filter(roster::contains)
    val fieldsReady = workgroupProjectError(proposal.project) == null && workgroupBriefError(proposal.brief) == null

    fun updateRole(value: WorkgroupRole) {
        val roles = proposal.roles.toMutableList()
        roles[index] = value
        onChange(proposal.copy(roles = roles))
        feedback = null
    }

    BackHandler(enabled = role != null) { index = -1 }
    Column(Modifier.fillMaxWidth().fillMaxHeight(.9f)) {
        HermesPageTopBar(if (role == null) "工作组" else "职责说明", { if (role == null) onBack() else index = -1 }) {
            TextButton(onClick = refresh, enabled = !refreshing) { Text(if (refreshing) "刷新中…" else "刷新名单") }
            if (role == null) {
                Button(
                    enabled = editable && hostAllowed && host != null && selected.size in 2..6 && fieldsReady,
                    onClick = {
                        try {
                            onDone(proposal.copy(members = selected))
                        } catch (failure: Exception) {
                            feedback = failure.message ?: "工作组草稿未能保存"
                        }
                    },
                ) { Text("完成") }
            }
        }
        if (role != null) {
            val match = workgroupRoleMatch(role, roster, known, label)?.takeIf { it.seat == true }
            WorkgroupInviteRole(
                role,
                editable,
                ::updateRole,
                matchLabel = match?.let { label(it.id) },
                canSelect = match != null && match.id !in selected && selected.size < MAX_WORKGROUP_MEMBERS && hostAllowed,
                onSelect = {
                    if (match != null && match.id in roster) {
                        onChange(proposal.copy(members = chooseWorkgroupMember(selected, match.id, true)))
                        index = -1
                    }
                },
                onRemove = {
                    onChange(proposal.copy(roles = proposal.roles.filterIndexed { i, _ -> i != index }))
                    index = -1
                },
            )
        } else {
            WorkgroupInviteForm(
                p,
                proposal,
                roster,
                selected,
                label,
                editable,
                known,
                feedback ?: error,
                scroll,
                onChange,
                materials,
                onEditRole = { index = it },
            )
        }
    }
}
