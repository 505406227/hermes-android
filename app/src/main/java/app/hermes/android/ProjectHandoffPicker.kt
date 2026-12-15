package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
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
internal fun ProjectHandoffPicker(
    origin: WorkgroupOrigin,
    groups: HostedGroups,
    blobs: ComposerAttachmentStore,
    store: WorkgroupDraftStore,
    plan: WorkgroupProposal,
    onEdit: (WorkgroupProposal) -> Unit,
    actions: WorkgroupMaterialActions,
) {
    val host = origin.room?.profile ?: origin.host
    val choices =
        remember(groups.rooms, host, plan.project, store.decisionRevision) {
            projectHandoffChoices(plan.project, host, groups.rooms.mapNotNull(store::projectStage), store::decisions)
        }
    if (choices.isEmpty()) return
    var open by rememberSaveable(origin.key, host, plan.project) { mutableStateOf(false) }
    TextButton(enabled = !actions.busy, onClick = { open = true }) { Text("从各阶段决定编交接单") }
    if (!open) return
    val scheme = MaterialTheme.colorScheme
    var picked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var files by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val selected = choices.filter { it.key in picked }
    AlertDialog(
        onDismissRequest = { if (!actions.busy) open = false },
        title = { Text("${plan.project} · 跨阶段交接单", color = scheme.onSurface) },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                itemsIndexed(choices, key = { _, choice -> choice.key }) { index, choice ->
                    val entry = choice.entry
                    val checked = choice.key in picked
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = choices.size)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val label = "${entry.source.stage.label} · #${entry.decision.seq} ${entry.decision.text}"
                        WorkgroupMemberChoice(label, label, checked, !actions.busy) {
                            picked = if (it) picked + choice.key else picked - choice.key
                        }
                        if (checked) {
                            entry.decision.action?.let {
                                Text("验收条件 · ${it.criteria}", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                            }
                            entry.decision.verification?.takeIf { choice.evidenceRoom != null }?.let {
                                Text(
                                    text = "${it.status} · ${it.result}",
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            for (file in choice.files()) {
                                val name = "附件 · ${file.name}（${file.room.name} #${file.seq}）"
                                WorkgroupMemberChoice(name, name, file.key in files, !actions.busy) {
                                    files = if (it) files + file.key else files - file.key
                                }
                            }
                        }
                    }
                }
                if (actions.busy) {
                    item(key = "busy") {
                        SettingsNoticeCard(text = "正在准备交接材料…", tone = HermesBadgeTone.Neutral)
                    }
                }
                if (actions.error.isNotBlank()) {
                    item(key = "error") {
                        SettingsNoticeCard(text = actions.error, tone = HermesBadgeTone.Danger)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selected.isNotEmpty() && !actions.busy,
                onClick = {
                    actions.addHandoff({
                        loadProjectHandoff(selected, files.toSet(), actions.selected, groups, blobs)
                    }) { imported, attachments ->
                        val latest =
                            projectHandoffChoices(
                                plan.project,
                                host,
                                groups.rooms.mapNotNull(store::projectStage),
                                store::decisions,
                            )
                        check(
                            selected.all { chosen ->
                                latest.any {
                                    it.key == chosen.key &&
                                        it.entry.decision == chosen.entry.decision &&
                                        it.evidenceRoom?.key == chosen.evidenceRoom?.key
                                }
                            },
                        ) { "来源权限或决定已变化，请重新选择材料" }
                        onEdit(store.appendHandoff(origin.key, plan, imported.sheet, attachments))
                        open = false
                    }
                },
            ) { Text("加入会议草稿（${selected.size}）") }
        },
        dismissButton = { TextButton(enabled = !actions.busy, onClick = { open = false }) { Text("取消") } },
        containerColor = scheme.surfaceContainerHigh,
    )
}
