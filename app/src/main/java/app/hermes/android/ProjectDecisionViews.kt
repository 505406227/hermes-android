package app.hermes.android

import android.app.DatePickerDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import java.text.DateFormat
import java.time.LocalDate
import java.util.Date

@Composable
internal fun ProjectDecisionEditor(
    p: Palette,
    source: ProjectStageRoom,
    event: HostedGroupEvent,
    previous: ProjectDecision?,
    entries: List<ProjectTimelineEntry>,
    rooms: List<HostedGroupRoom>,
    onSave: (String?, ProjectAction?) -> Unit,
    onVerify: (ProjectTimelineEntry, Boolean, String) -> Unit,
    onOpenEvidence: (HostedGroupRoom, String) -> Unit,
    onPrepareAssignment: ((String) -> Boolean)?,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var text by rememberSaveable(source.room.key, event.id) {
        mutableStateOf(previous?.text ?: (event.workgroupReply()?.readableText ?: event.text).workgroupInputLimit(MAX_WORKGROUP_BRIEF))
    }
    var error by remember(event.id) { mutableStateOf<String?>(null) }
    var actionable by rememberSaveable { mutableStateOf(previous?.action != null) }
    var owner by rememberSaveable { mutableStateOf(previous?.action?.owner.orEmpty()) }
    var due by rememberSaveable { mutableStateOf(previous?.action?.due.orEmpty()) }
    var criteria by rememberSaveable { mutableStateOf(previous?.action?.criteria.orEmpty()) }
    var verifying by rememberSaveable { mutableStateOf(false) }
    val actions = entries.filter { it.decision.action != null }
    val ready = text.isNotBlank() && (!actionable || (owner.isNotBlank() && due.isNotBlank() && criteria.isNotBlank()))

    fun save(block: () -> Unit) {
        try {
            block()
            onDismiss()
        } catch (failure: Exception) {
            error = failure.message ?: "决定未能保存"
        }
    }
    if (verifying) {
        VerifyProjectAction(
            actions = actions,
            event = event,
            onVerify = { target, passed, result ->
                save { onVerify(target, passed, result) }
            },
            error = error,
            onDismiss = {
                error = null
                verifying = false
            },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (previous == null) "记为项目决定" else "编辑项目决定", color = scheme.onSurface) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesTonalBadge(
                    text = "${source.room.name} · ${event.author} #${event.seq}",
                    tone = HermesBadgeTone.Secondary,
                    tabular = true,
                )
                WorkgroupTextInput(text, "已确认的决定", MAX_WORKGROUP_BRIEF, true, minLines = 3) { text = it }
                if (event.files.isNotEmpty()) {
                    Text(
                        text = "来源附件 · " + event.files.joinToString("、") { it.name },
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(onClick = { actionable = !actionable }) { Text(if (actionable) "改为普通决定" else "转为行动项") }
                if (actionable) {
                    val owners = listOf(PROJECT_SELF to "我") + source.room.members.map { it.id to it.label }
                    ProjectChoice("负责人", owners.firstOrNull { it.first == owner }?.second ?: owner.ifBlank { "请选择" }, owners) { owner = it }
                    val context = LocalContext.current
                    TextButton(
                        onClick = {
                            val day = runCatching { LocalDate.parse(due) }.getOrDefault(LocalDate.now())
                            DatePickerDialog(
                                context,
                                { _, y, m, d -> due = LocalDate.of(y, m + 1, d).toString() },
                                day.year,
                                day.monthValue - 1,
                                day.dayOfMonth,
                            ).show()
                        },
                    ) { Text("期限 · ${due.ifBlank { "选择日期" }}", style = MaterialTheme.typography.labelLarge.tabular()) }
                    WorkgroupTextInput(criteria, "验收条件", MAX_WORKGROUP_BRIEF, true, minLines = 2) { criteria = it }
                    if (onPrepareAssignment != null) {
                        TextButton(
                            enabled = ready,
                            onClick = {
                                save {
                                    val action = ProjectAction(owner, due, criteria.trim())
                                    val draft = action.assignment(source.room, event.seq, text)
                                    onSave(text, action)
                                    check(onPrepareAssignment(draft)) { "行动项已保存，交办草稿未能加入" }
                                }
                            },
                        ) { Text("保存并准备交办草稿") }
                    }
                    previous?.let { ProjectVerificationView(it, rooms, onOpenEvidence) }
                }
                if (actions.isNotEmpty()) TextButton(onClick = { verifying = true }) { Text("用此消息验证行动项") }
                if (previous != null) TextButton(onClick = { save { onSave(null, null) } }) { Text("移出时间线") }
                error?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Danger) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { save { onSave(text, if (actionable) ProjectAction(owner, due, criteria.trim()) else null) } },
                enabled = ready,
            ) { Text("保存决定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        containerColor = scheme.surfaceContainerHigh,
    )
}

@Composable
internal fun ProjectChoice(
    label: String,
    current: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) { Text("$label · $current") }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = scheme.surfaceContainerHigh,
        ) {
            for ((value, title) in options) {
                DropdownMenuItem(
                    text = { Text(title, color = scheme.onSurface) },
                    onClick = {
                        onSelect(value)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun VerifyProjectAction(
    actions: List<ProjectTimelineEntry>,
    event: HostedGroupEvent,
    onVerify: (ProjectTimelineEntry, Boolean, String) -> Unit,
    error: String?,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var roomId by rememberSaveable { mutableStateOf("") }
    var decisionId by rememberSaveable { mutableStateOf("") }
    var passed by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var result by rememberSaveable {
        mutableStateOf((event.workgroupReply()?.readableText ?: event.text).workgroupInputLimit(MAX_WORKGROUP_BRIEF))
    }
    val target = actions.find { it.source.room.key == roomId && it.decision.eventId == decisionId }
    var choosing by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("记录验证结果", color = scheme.onSurface) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box {
                    TextButton(onClick = { choosing = true }) { Text(target?.decision?.text ?: "选择本项目的行动项") }
                    DropdownMenu(
                        expanded = choosing,
                        onDismissRequest = { choosing = false },
                        containerColor = scheme.surfaceContainerHigh,
                    ) {
                        actions.forEach { entry ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "${entry.source.stage.label} #${entry.decision.seq} · ${entry.decision.text}",
                                        color = scheme.onSurface,
                                    )
                                },
                                onClick = {
                                    roomId = entry.source.room.key
                                    decisionId = entry.decision.eventId
                                    choosing = false
                                },
                            )
                        }
                    }
                }
                target?.decision?.action?.let {
                    Text("验收条件 · ${it.criteria}", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                ProjectChoice(
                    "验证结论",
                    when (passed) {
                        true -> "通过"
                        false -> "未通过"
                        null -> "请选择"
                    },
                    listOf("yes" to "通过", "no" to "未通过"),
                ) { passed = it == "yes" }
                WorkgroupTextInput(result, "验证结果", MAX_WORKGROUP_BRIEF, true, minLines = 2) { result = it }
                Text(
                    text = "原始证据 · ${event.author} #${event.seq}",
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall.tabular(),
                )
                error?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Danger) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = target != null && passed != null && result.isNotBlank(),
                onClick = {
                    if (target != null) passed?.let { onVerify(target, it, result) }
                },
            ) { Text("保存验证") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("返回") } },
        containerColor = scheme.surfaceContainerHigh,
    )
}

@Composable
private fun ProjectVerificationView(
    decision: ProjectDecision,
    rooms: List<HostedGroupRoom>,
    onOpen: (HostedGroupRoom, String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val verification = decision.verification
    if (verification == null) {
        HermesTonalBadge(text = "待验证", tone = HermesBadgeTone.Neutral, tabular = false)
        return
    }
    val room = rooms.find { it.key == verification.source.roomKey }
    if (room == null) {
        Text("验证来源群已不可访问", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    } else {
        Text(
            text = "${verification.status} · ${verification.result}",
            color = if (verification.passed) semantic.success else semantic.danger,
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = { onOpen(room, verification.source.eventId) }) {
            Text("查看原始证据 · ${room.name} #${verification.seq}")
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ProjectTimelineDialog(
    p: Palette,
    project: String,
    entries: List<ProjectTimelineEntry>,
    rooms: List<HostedGroupRoom>,
    onOpen: (ProjectTimelineEntry) -> Unit,
    onOpenEvidence: (HostedGroupRoom, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$project · 决策时间线", color = scheme.onSurface) },
        text = {
            if (entries.isEmpty()) {
                Text("还没有项目决定", color = scheme.onSurfaceVariant)
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 440.dp),
                    verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                ) {
                    itemsIndexed(entries) { index, entry ->
                        val (source, decision) = entry
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = entries.size)
                                .clickable(onClickLabel = "查看来源消息") { onOpen(entry) }
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HermesTonalBadge(
                                text = "${source.stage.label} · ${dateFormat.format(Date(decision.confirmedAt))}",
                                tone = HermesBadgeTone.Secondary,
                                tabular = true,
                            )
                            Text(
                                text = decision.text,
                                color = scheme.onSurface,
                                style = MaterialTheme.typography.titleSmallEmphasized,
                            )
                            decision.action?.let {
                                Text(
                                    text = "${it.ownerLabel(source.room)} · 截止 ${it.due}",
                                    color = scheme.primary,
                                    style = MaterialTheme.typography.labelLarge.tabular(),
                                )
                                Text("验收条件 · ${it.criteria}", color = scheme.onSurface, style = MaterialTheme.typography.bodySmall)
                                ProjectVerificationView(decision, rooms, onOpenEvidence)
                            }
                            if (decision.files.isNotEmpty()) {
                                Text(
                                    text = "附件 · " + decision.files.joinToString("、"),
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Text(
                                text = "查看来源 · ${source.room.name} #${decision.seq}",
                                color = scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall.tabular(),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        containerColor = scheme.surfaceContainerHigh,
    )
}
