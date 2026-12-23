package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors

internal val GROUP_APPROVAL_ALLOWED_CHOICES: Set<String> = setOf("once", "deny")

internal data class GroupApprovalPresentation(
    val part: Part.Approval,
    val actionable: Boolean,
    val fallbackNotice: String? = null,
)

internal fun sanitizeGroupApproval(info: ApprovalInfo): GroupApprovalPresentation {
    val allowed = if (info.editUnavailable) setOf("deny") else GROUP_APPROVAL_ALLOWED_CHOICES
    val seen = linkedSetOf<String>()
    val filtered =
        buildList {
            for (choice in info.choices) {
                val normalized = choice.trim().lowercase()
                if (normalized in allowed && seen.add(normalized)) {
                    add(normalized)
                }
            }
        }
    val part = info.toPart().copy(choices = filtered)
    val actionable = filtered.isNotEmpty()
    val notice =
        if (!actionable) {
            if (info.editUnavailable) {
                "修改内容不完整，暂时不能批准"
            } else {
                "请在桌面端处理这项审批"
            }
        } else {
            null
        }
    return GroupApprovalPresentation(part = part, actionable = actionable, fallbackNotice = notice)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GroupActionCards(
    p: Palette,
    room: HostedGroupRoom,
    history: HostedGroupHistory,
    busy: Boolean,
    request: InboxTarget.Group?,
    pendingSend: Boolean,
    synced: Boolean,
    readState: MessageReadState? = null,
    canAct: (HostedGroupAction) -> Boolean,
    onRevealed: (Boolean) -> Unit,
    onAnswer: (HostedGroupAction, String) -> Unit,
    onDiscard: (HostedGroupAction) -> Unit,
) {
    val list = rememberLazyListState()
    val actions = history.actions
    if (synced) GroupRequestReading(readState, room, actions, list)
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    LaunchedEffect(request, actions, pendingSend, synced) {
        if (request == null) return@LaunchedEffect
        if (request.pendingSend) {
            onRevealed(pendingSend)
        } else {
            val selected = request.action
            val index = if (selected == null) actions.indices.firstOrNull() ?: -1 else actions.indexOfFirst(selected::sameCard)
            if (index >= 0) {
                list.scrollToItem(index)
                onRevealed(true)
            } else if (synced) {
                onRevealed(false)
            }
        }
    }
    if (actions.isEmpty()) return
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).padding(vertical = 4.dp),
        state = list,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(actions, key = { it.listKey() }) { action ->
            val name = room.members.find { it.id == action.memberId }?.label ?: action.memberId
            when (action.kind) {
                "approval" -> {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        HermesTonalBadge(text = name, tone = HermesBadgeTone.Secondary, tabular = false)
                        val info = action.approval
                        if (info == null) {
                            val waitingShape = RoundedCornerShape(16.dp)
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(waitingShape)
                                    .background(p.surface, waitingShape)
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                            ) {
                                ResponseWaitingDots(p, description = "读取审批详情")
                            }
                        } else {
                            val presentation = sanitizeGroupApproval(info)
                            ApprovalCard(
                                p = p,
                                part = presentation.part,
                                busy = busy,
                                available = canAct(action),
                                blocked = !presentation.actionable,
                                feedback = presentation.fallbackNotice,
                            ) { choice ->
                                val normalized = choice.trim().lowercase()
                                if (normalized in presentation.part.choices) {
                                    onAnswer(action, normalized)
                                }
                            }
                        }
                    }
                }
                "retry" -> {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .hermesAttention(p, active = true)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                name,
                                color = p.ink,
                                style = typography.titleSmallEmphasized,
                                modifier = Modifier.weight(1f),
                            )
                            HermesTonalBadge(text = "待重试", tone = HermesBadgeTone.Warning, tabular = false)
                        }
                        Button(
                            onClick = { onAnswer(action, "") },
                            shapes = ButtonDefaults.shapes(),
                            enabled = !busy && canAct(action),
                            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentInk),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("重试成员任务", style = typography.labelLarge)
                        }
                    }
                }
                "discard" -> {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .hermesAttention(p, active = true)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                name,
                                color = p.ink,
                                style = typography.titleSmallEmphasized,
                                modifier = Modifier.weight(1f),
                            )
                            HermesTonalBadge(text = "待确认", tone = HermesBadgeTone.Danger, tabular = false)
                        }
                        FilledTonalButton(
                            onClick = { onDiscard(action) },
                            shapes = ButtonDefaults.shapes(),
                            enabled = !busy && canAct(action),
                            colors =
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor = semantic.dangerContainer,
                                    contentColor = semantic.onDangerContainer,
                                ),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("放弃待确认任务", style = typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}
