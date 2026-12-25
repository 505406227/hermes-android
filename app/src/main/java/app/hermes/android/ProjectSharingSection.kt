package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun ProjectRecord.sharingSummary(
    visible: Set<String>,
    botLabels: Map<String, String> = emptyMap(),
): String {
    val names = agents ?: return "未提供完整成员名单"
    val known = names.filter { it in visible }.map { botLabels[it]?.takeIf(String::isNotBlank) ?: it }
    return buildList {
        addAll(known)
        if (known.size != names.size) add("另有 ${names.size - known.size} 个不可见 Bot")
    }.joinToString("、")
}

@Composable
internal fun ProjectSharingSection(
    record: ProjectRecord,
    access: ProjectSessionAccess,
    enabled: Boolean,
    botLabels: Map<String, String> = emptyMap(),
    onReview: (ProjectChange) -> Unit,
) {
    val grants = access.sharingGrants()
    val original = record.agents
    var selected by remember(record, grants) { mutableStateOf(original.orEmpty()) }
    val blocked =
        access.sharingIssue(record.profile) ?: when {
            original == null || record.profile !in original -> "未能核对完整成员名单"
            original.any { it !in grants } -> "部分成员无管理权限"
            record.archived -> "归档项目需要先恢复"
            else -> null
        }
    SettingsSectionHeader("共享给 Bot")
    Text(record.sharingSummary(grants.keys, botLabels))
    if (blocked != null || original == null) {
        ProfileSettingsRow("调整共享成员", enabled = false, showChevron = false)
        Text("只读 · ${blocked ?: "未能核对完整成员名单"}", style = MaterialTheme.typography.bodySmall)
        return
    }

    var opened by remember(record, grants) { mutableStateOf(false) }
    Text("可管理共享。保存会替换完整名单。", style = MaterialTheme.typography.bodySmall)
    ProfileSettingsRow("调整共享成员", enabled = enabled) { opened = true }
    if (!enabled) Text("请先完成当前操作", style = MaterialTheme.typography.bodySmall)
    if (!opened) return
    val proposal = ProjectSharing.review(record, selected, grants)
    HermesConfirmDialog(
        title = "选择共享成员",
        confirmLabel = "核对变更",
        cancelLabel = "返回",
        confirmEnabled = proposal != null && enabled,
        onDismiss = { opened = false },
        onConfirm = {
            if (proposal != null) {
                opened = false
                onReview(ProjectChange.share(record, proposal))
            }
        },
        body = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(record.fields.name, style = MaterialTheme.typography.titleMedium)
                Text("共享后，成员能看见项目资料及关联的服务器目录。至少保留一个 Bot。")
                grants.keys
                    .sortedWith(
                        compareBy<String> {
                            it !in original
                        }.thenBy { it },
                    ).forEach { name ->
                        val checked = name in selected
                        val display = botLabels[name]?.takeIf(String::isNotBlank) ?: name
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .toggleable(
                                        checked,
                                        role = Role.Checkbox,
                                    ) { use ->
                                        selected = if (use) selected + name else selected - name
                                    }.padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Text(if (name == record.profile) "$display · 当前 Bot" else display)
                        }
                    }
                if (selected.isEmpty()) Text("请选择至少一个成员", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

internal fun ProjectSharing.effect(owner: String): String =
    buildString {
        appendLine("新增 · ${added.joinToString("、").ifEmpty { "无" }}")
        appendLine("移除 · ${removed.joinToString("、").ifEmpty { "无" }}")
        appendLine("保存后 · ${members.joinToString("、")}")
        if (owner in removed) appendLine("当前 Bot 将失去本项目。保存后将返回项目列表。")
        if (removed.isNotEmpty()) appendLine("被移除的 Bot 将看不到本项目，若正使用此项目，其当前项目选择会一并清除。")
        append("服务器会写入整份名单。若有其他人同时编辑，请先刷新核对。")
    }
