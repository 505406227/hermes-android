package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal data class AgentActivity(
    val id: String,
    val title: String,
    val status: SubState,
    val task: Part.Subagent? = null,
    val roster: SubagentRosterItem? = null,
    val report: String? = null,
) {
    val active: Boolean get() = status == SubState.RUNNING || status == SubState.QUEUED
    val child: String? get() = task?.childSessionId?.takeIf(String::isNotBlank)
    val detail: String get() = buildList {
        if (title.length > 16 && report == null) add(title)
        task?.let { part ->
            part.summary.takeIf(String::isNotBlank)?.let(::add)
            part.preview.takeIf(String::isNotBlank)?.let(::add)
            part.currentTool.takeIf(String::isNotBlank)?.let { add(if (active) "正在使用 $it" else "上次使用 $it") }
            part.outputTail.takeIf(String::isNotBlank)?.let(::add)
            if (part.filesRead.isNotEmpty()) add("读取文件\n" + part.filesRead.joinToString("\n"))
            if (part.filesWritten.isNotEmpty()) add("写入文件\n" + part.filesWritten.joinToString("\n"))
        }
        report?.takeIf(String::isNotBlank)?.let(::add)
    }.distinct().joinToString("\n\n").ifBlank { title }
}

/** Only the owning conversation contributes history. A roster ID is never a child transcript ID. */
internal fun agentHistory(
    timeline: List<SubagentTimelineMessage>,
    live: List<Part>,
    roster: List<SubagentRosterItem>,
    owners: Set<String>,
    denied: (String) -> Boolean,
): List<AgentActivity> {
    val tasks = linkedMapOf<String, AgentActivity>()
    val reports = linkedMapOf<String, Part.DelegationNotice>()
    val current = roster.filter { it.sessionId in owners && !denied(it.subagentId) }
        .associateBy { it.subagentId }
    val consumed = hashSetOf<String>()
    fun add(part: Part.Subagent) {
        val source = part.sourceSubagentId.ifBlank { part.subagentId }
        if (denied(source) || denied(part.subagentId)) return
        if (part.childSessionId?.let { it in owners || it.isNotBlank() && denied(it) } == true) return
        val batchKey = "batch:${part.delegationId}:${part.taskIndex}"
        val byId = "id:$source"
        val taskKey = when {
            part.delegationId.isBlank() || byId in tasks -> byId
            tasks[batchKey]?.task?.let { !it.sameChild(part) } == true -> byId
            else -> batchKey
        }
        val match = current[source] ?: current[part.subagentId]
        if (match != null) consumed.add(match.subagentId)
        val old = tasks[taskKey]?.task
        val item = when {
            old == null -> part
            old.isTerminalSubagent() && !part.isTerminalSubagent() -> old
            else -> part.copy(
                childSessionId = part.childSessionId?.takeIf(String::isNotBlank) ?: old.childSessionId,
                goal = part.goal.ifBlank { old.goal },
                summary = part.summary.ifBlank { old.summary },
                outputTail = part.outputTail.ifBlank { old.outputTail },
            )
        }
        val status = if (item.isTerminalSubagent()) item.status else match?.status?.takeIf(String::isNotBlank) ?: item.status
        tasks[taskKey] = AgentActivity(
            taskKey,
            item.goal.ifBlank { match?.goal.orEmpty() }.ifBlank { "子代理任务" },
            subStateOf(status),
            item,
            match,
        )
    }
    fun record(part: Part.DelegationNotice) {
        val id = part.delegationId?.takeIf(String::isNotBlank)
            ?: java.util.UUID.nameUUIDFromBytes(part.rawText.toByteArray()).toString()
        reports[id] = part
    }
    for (row in timeline) {
        val message = row.message
        if (message.role == "user") {
            archivedDelegationText(message.plainText)?.let(::record)
        } else {
            for (part in message.parts) {
                if (part is Part.Subagent) add(part)
                if (part is Part.DelegationNotice) record(part)
            }
        }
    }
    for (part in live) {
        if (part is Part.Subagent) add(part)
        if (part is Part.DelegationNotice) record(part)
    }
    for ((id, report) in reports) {
        val related = tasks.values.filter { it.task?.delegationId == id }
        val body = report.rawText.ifBlank { report.displayText.orEmpty() }
        if (related.size == 1) {
            val item = related.single()
            tasks[item.id] = item.copy(report = body)
        } else {
            val key = "report:$id"
            val caption = report.caption()
            tasks[key] = AgentActivity(key, caption.label(report.taskCount), caption.status, report = body)
        }
    }
    for ((id, item) in current) {
        if (id in consumed) continue
        tasks["id:$id"] = AgentActivity(
            "id:$id", item.goal.ifBlank { "子代理任务" }, subStateOf(item.status), roster = item,
        )
    }
    return tasks.values.toList().asReversed().sortedByDescending { it.active }
}

@Composable
internal fun SubagentHistoryPane(
    session: SessionState,
    profile: String,
    roster: List<SubagentRosterItem>,
    worktrees: List<SafeWorktreeItem>,
    controller: SprintWorkspaceController,
    sessionActions: (@Composable () -> Unit)? = null,
    load: (Part.Subagent) -> Unit,
    page: suspend (String, Int) -> HistoryPage?,
) {
    val colors = MaterialTheme.colorScheme
    val ready = !session.noMore && !session.awaitingHistory && !session.directoryOpening &&
        !session.historyRetrying && session.historyError == null && session.forkPreview.isEmpty()
    LaunchedEffect(session, session.historySessionId, profile, ready) {
        if (ready) completeParentHistory(session, page)
    }
    val live = session.live
    val parent = session.sessionId ?: session.key
    val owners = setOfNotNull(session.sessionId, session.historySessionId, session.storedSessionId)
    val past = session.retainedSubagents
    val messages = session.displayHistory
    val admission = live?.native?.admissionId
    val watch = session.subagentWatchStatus
    val confirmed = session.confirmedSubagentTargets
    val notice = live?.native?.delegationNoticeMessage(live.startedAt)
    val rows = remember(messages, past, admission, watch, confirmed, notice) {
        subagentTimelineMessages(
            messages, past, admission,
            observationUnconfirmed = watch != null && watch != NativeSubagentWatchStatus.Following,
            confirmedTargets = confirmed, showUnanchored = true,
        ).withLiveDelegationNotice(notice)
    }
    val activities = agentHistory(rows, live?.parts.orEmpty(), roster, owners) {
        controller.isPhysicalSessionDenied(profile, it)
    }
    val threads = controller.subagentThreadsFor(profile, parent)
    var focus by remember(session, profile, parent) { mutableStateOf<String?>(null) }
    val selection = activities.singleOrNull { it.id == focus }
    val list = rememberLazyListState()
    if (focus != null && selection == null) LaunchedEffect(focus) { focus = null }
    if (selection != null) {
        BackHandler(enabled = LocalPaneBackEnabled.current) { focus = null }
        key(selection.id, selection.child) {
            val task = selection.task
            val child = selection.child
            val thread = child?.let(threads::get)
            if (task != null && child != null) {
                LaunchedEffect(child) {
                    if (thread?.denied != true && shouldTriggerSubagentThreadLoad(thread)) load(task)
                }
            }
            val anchor = remember(child) { child?.let { controller.subagentScrollAnchor(profile, parent, it) } }
            SubagentThreadReader(
                p = LocalPalette.current,
                title = selection.title,
                messages = thread?.messages.orEmpty(),
                running = selection.active,
                loading = thread?.loading == true,
                hasMore = thread?.hasMore == true,
                onRefresh = if (task != null && child != null) ({ load(task) }) else null,
                onDismiss = { focus = null },
                initialAnchorKey = anchor?.first,
                initialAnchorOffset = anchor?.second ?: 0,
                onAnchorChanged = { name, offset ->
                    if (child != null) controller.saveSubagentScrollAnchor(profile, parent, child, name, offset)
                },
                error = thread?.error,
                denied = thread?.denied == true,
                summary = selection.detail,
                status = selection.status,
            )
        }
        return
    }
    if (sessionActions == null && activities.isEmpty() && worktrees.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("本会话还没有子代理记录", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().testTag("agent-history").padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (sessionActions != null) {
            item(key = "session-actions") { sessionActions() }
            if (activities.isEmpty() && worktrees.isEmpty()) {
                item { Text("本会话还没有子代理记录", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        for (active in listOf(true, false)) {
            val section = activities.filter { it.active == active }
            if (section.isEmpty()) continue
            item(key = "section-$active") {
                Text(
                    (if (active) "子代理 · 进行中" else "子代理 · 历史记录") + "  ${section.size}",
                    Modifier.padding(start = 6.dp, top = 9.dp, bottom = 3.dp),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold, color = colors.primary,
                )
            }
            items(section, key = { it.id }) { row ->
                Column(
                    Modifier.fillMaxWidth().heightIn(min = HandTarget).clip(MaterialTheme.shapes.medium)
                        .background(colors.surfaceContainerLow)
                        .clickable(role = Role.Button, onClickLabel = "查看过程") { focus = row.id }
                        .padding(horizontal = 8.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    AgentStatusLine(row.title, row.status)
                    val meta = listOfNotNull(
                        (row.task?.model ?: row.roster?.model)?.takeIf(String::isNotBlank)?.let(::shortModelDisplayName),
                        row.task?.toolCount?.takeIf { it > 0 }?.let { "$it 次工具调用" },
                        row.task?.durationSeconds?.takeIf { it > 0 }?.let { "${it.toInt()} 秒" }
                            ?: row.roster?.elapsedMs?.takeIf { it > 0 }?.let { "${it / 1000} 秒" },
                        row.roster?.worktreeBranch?.takeIf(String::isNotBlank)?.let(::sanitizeWorktreeBranch),
                    )
                    if (meta.isNotEmpty()) {
                        Text(meta.joinToString(" · "), Modifier.padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }
        items(worktrees) { wt ->
            HermesListRow(
                title = sanitizeWorktreeBranch(wt.branch),
                subtitle = listOfNotNull(sanitizeWorktreeShortName(wt.repoShortName), wt.goal?.takeIf(String::isNotBlank))
                    .joinToString(" · ").ifBlank { "工作分支" },
                icon = AppIconName.Tool,
            )
        }
    }
}
