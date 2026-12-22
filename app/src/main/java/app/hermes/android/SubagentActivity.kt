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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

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

internal val LocalSubagentControlClient =
    staticCompositionLocalOf<SubagentControlClient?> { null }

internal val LocalTeammateTargetOpener =
    staticCompositionLocalOf<((TeammateDeliveryWait) -> Unit)?> { null }

internal fun resolveSubagentControlSessionId(
    sessionId: String?,
    storedSessionId: String?,
): String? =
    sessionId?.trim()?.takeIf(String::isNotEmpty)
        ?: storedSessionId?.trim()?.takeIf(String::isNotEmpty)

internal fun resolveSubagentControlSessionId(session: SessionState): String? =
    resolveSubagentControlSessionId(session.sessionId, session.storedSessionId)

/**
 * Resolves the canonical Hermes `subagent_id` for control RPCs (`subagent.steer`,
 * `subagent.interrupt`, `subagent.tail`). Never substitutes a child transcript session ID.
 */
internal fun resolveSubagentTargetId(activity: AgentActivity): String? {
    val fromTask =
        activity.task?.sourceSubagentId?.trim()?.takeIf(String::isNotEmpty)
            ?: activity.task?.subagentId?.trim()?.takeIf(String::isNotEmpty)
    return fromTask ?: activity.roster?.subagentId?.trim()?.takeIf(String::isNotEmpty)
}

internal fun mergeSubagentSummaryWithTail(
    summary: String,
    tail: SubagentTailSnapshot?,
): String {
    val base = summary.trim()
    val liveTail = tail?.takeIf { it.available }?.text?.let(::sanitizeFreeTextHostPaths)?.trim().orEmpty()
    if (liveTail.isEmpty()) return base
    val tailBlock =
        buildString {
            append("实时输出尾部")
            if (tail?.truncated == true) append("（已截断）")
            append('\n')
            append(liveTail)
        }
    if (base.isEmpty()) return tailBlock
    if (base.contains(liveTail)) {
        return if (tail?.truncated == true && !base.contains("已截断")) {
            "$base\n\n（实时输出已截断）"
        } else {
            base
        }
    }
    return "$base\n\n$tailBlock"
}

internal fun isSubagentControlUnsupportedError(error: Throwable): Boolean {
    val rpc = error as? NativeGatewayRpcException
    if (rpc != null) {
        if (rpc.code in setOf(-32601, 4003)) return true
        val reason = rpc.reason.lowercase()
        if (reason in setOf("method_not_found", "unknown_method", "command_unavailable", "permission_denied")) {
            return true
        }
    }
    val api = error as? ApiException
    if (api != null && api.httpCode in setOf(404, 405, 501, 4003, -32601)) return true
    val msg = error.message.orEmpty().lowercase()
    return "method_not_found" in msg ||
        "method not found" in msg ||
        "unknown_method" in msg ||
        "unknown method" in msg ||
        "not supported" in msg ||
        "unsupported" in msg ||
        "permission_denied" in msg
}

/**
 * Coordinates subagent steering/interruption/tail and session background process inspection
 * with strict stale-scope fencing (`isCurrent`) and graceful degradation when unsupported.
 */
internal class SubagentPaneControlController(
    private val client: SubagentControlClient,
    private val profile: String,
    private val sessionId: String,
    private val isCurrent: () -> Boolean = { true },
) {
    var processes by mutableStateOf<List<BackgroundProcessEntry>>(emptyList())
        private set
    var processesLoading by mutableStateOf(false)
        private set
    var processesUnsupported by mutableStateOf(false)
        private set
    var processBusy by mutableStateOf(false)
        private set
    var processFeedback by mutableStateOf<String?>(null)
        private set

    val tails = mutableStateMapOf<String, SubagentTailSnapshot>()
    val interventionBusyBySubagent = mutableStateMapOf<String, Boolean>()
    val interventionFeedbackBySubagent = mutableStateMapOf<String, String>()

    suspend fun refreshTail(subagentId: String): SubagentTailSnapshot? {
        val cleanId = subagentId.trim()
        if (cleanId.isEmpty() || !isCurrent()) return null
        return try {
            val snapshot = client.tailSubagent(profile, sessionId, cleanId)
            if (!isCurrent()) return null
            tails[cleanId] = snapshot
            snapshot
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    suspend fun steer(
        subagentId: String,
        text: String,
    ): SubagentSteerOutcome? {
        val cleanId = subagentId.trim()
        val cleanText = text.trim()
        if (cleanId.isEmpty() || cleanText.isEmpty() || !isCurrent()) return null
        if (interventionBusyBySubagent[cleanId] == true) return null
        interventionBusyBySubagent[cleanId] = true
        interventionFeedbackBySubagent.remove(cleanId)
        return try {
            val outcome = client.steerSubagent(profile, sessionId, cleanId, cleanText)
            if (!isCurrent()) return null
            interventionFeedbackBySubagent[cleanId] = outcome.status.label
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isCurrent()) {
                interventionFeedbackBySubagent[cleanId] =
                    if (isSubagentControlUnsupportedError(error)) {
                        "当前服务器暂不支持引导运行中的子代理"
                    } else {
                        sanitizeFreeTextHostPaths(error.message.orEmpty()).ifBlank { "发送引导失败，请重试" }
                    }
            }
            null
        } finally {
            interventionBusyBySubagent.remove(cleanId)
        }
    }

    suspend fun interrupt(subagentId: String): SubagentInterruptOutcome? {
        val cleanId = subagentId.trim()
        if (cleanId.isEmpty() || !isCurrent()) return null
        if (interventionBusyBySubagent[cleanId] == true) return null
        interventionBusyBySubagent[cleanId] = true
        interventionFeedbackBySubagent.remove(cleanId)
        return try {
            val outcome = client.interruptSubagent(profile, sessionId, cleanId)
            if (!isCurrent()) return null
            interventionFeedbackBySubagent[cleanId] =
                if (outcome.found) "已请求中断子代理" else "子代理已结束或不在运行中"
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isCurrent()) {
                interventionFeedbackBySubagent[cleanId] =
                    if (isSubagentControlUnsupportedError(error)) {
                        "当前服务器暂不支持中断子代理"
                    } else {
                        sanitizeFreeTextHostPaths(error.message.orEmpty()).ifBlank { "中断子代理失败，请重试" }
                    }
            }
            null
        } finally {
            interventionBusyBySubagent.remove(cleanId)
        }
    }

    suspend fun refreshProcesses(): List<BackgroundProcessEntry> {
        if (!isCurrent() || processesUnsupported) return processes
        processesLoading = true
        return try {
            val loaded = client.listProcesses(profile, sessionId)
            if (!isCurrent()) return processes
            processes = loaded
            loaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isCurrent()) {
                if (isSubagentControlUnsupportedError(error)) {
                    processesUnsupported = true
                    processes = emptyList()
                } else {
                    processFeedback =
                        sanitizeFreeTextHostPaths(error.message.orEmpty()).ifBlank { "无法读取后台进程列表" }
                }
            }
            processes
        } finally {
            processesLoading = false
        }
    }

    suspend fun killProcess(entry: BackgroundProcessEntry): ProcessKillOutcome? {
        if (!isCurrent() || processBusy) return null
        val targetSession = entry.sessionId.trim().ifBlank { sessionId }
        processBusy = true
        processFeedback = null
        return try {
            val outcome = client.killProcess(profile, targetSession, entry.processId)
            if (!isCurrent()) return null
            processFeedback =
                buildString {
                    append(outcome.status.label)
                    outcome.error?.takeIf(String::isNotBlank)?.let {
                        append("：")
                        append(it)
                    }
                }
            refreshProcessesAfterMutation()
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isCurrent()) {
                processFeedback =
                    if (isSubagentControlUnsupportedError(error)) {
                        "当前服务器暂不支持终止后台进程"
                    } else {
                        sanitizeFreeTextHostPaths(error.message.orEmpty()).ifBlank { "终止后台进程失败" }
                    }
            }
            null
        } finally {
            processBusy = false
        }
    }

    suspend fun stopAllProcesses(): ProcessStopOutcome? {
        if (!isCurrent() || processBusy) return null
        processBusy = true
        processFeedback = null
        return try {
            val outcome = client.stopProcesses(profile, sessionId)
            if (!isCurrent()) return null
            processFeedback =
                if (outcome.killed > 0) {
                    "已停止 ${outcome.killed} 个后台进程"
                } else {
                    "当前没有运行中的后台进程"
                }
            refreshProcessesAfterMutation()
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isCurrent()) {
                processFeedback =
                    if (isSubagentControlUnsupportedError(error)) {
                        "当前服务器暂不支持停止后台进程"
                    } else {
                        sanitizeFreeTextHostPaths(error.message.orEmpty()).ifBlank { "停止后台进程失败" }
                    }
            }
            null
        } finally {
            processBusy = false
        }
    }

    private suspend fun refreshProcessesAfterMutation() {
        if (!isCurrent() || processesUnsupported) return
        try {
            val reloaded = client.listProcesses(profile, sessionId)
            if (isCurrent()) processes = reloaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep mutation feedback visible if follow-up refresh fails transiently.
        }
    }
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
    controlClient: SubagentControlClient? = LocalSubagentControlClient.current,
    onOpenTeammateTarget: ((TeammateDeliveryWait) -> Unit)? = LocalTeammateTargetOpener.current,
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val ready = !session.noMore && !session.awaitingHistory && !session.directoryOpening &&
        !session.historyRetrying && session.historyError == null && session.forkPreview.isEmpty()
    LaunchedEffect(session, session.historySessionId, profile, ready) {
        if (ready) completeParentHistory(session, page)
    }
    val live = session.live
    val parent = session.sessionId ?: session.key
    val controlSessionId = resolveSubagentControlSessionId(session)
    val alive = remember(session.key, profile, controlSessionId, controlClient) { AtomicBoolean(true) }
    DisposableEffect(session.key, profile, controlSessionId, controlClient) {
        alive.set(true)
        onDispose { alive.set(false) }
    }
    val paneControl =
        remember(session.key, profile, controlSessionId, controlClient) {
            if (controlClient != null && controlSessionId != null) {
                SubagentPaneControlController(
                    client = controlClient,
                    profile = profile,
                    sessionId = controlSessionId,
                    isCurrent = { alive.get() },
                )
            } else {
                null
            }
        }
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
    val waits = controller.teammateWaits[profile].orEmpty()
    val threads = controller.subagentThreadsFor(profile, parent)
    var focus by remember(session, profile, parent) { mutableStateOf<String?>(null) }
    var expandedInterventionId by remember(session, profile, parent) { mutableStateOf<String?>(null) }
    val selection = activities.singleOrNull { it.id == focus }
    val list = rememberLazyListState()
    if (focus != null && selection == null) LaunchedEffect(focus) { focus = null }
    LaunchedEffect(paneControl, activities.size, roster.size) {
        paneControl?.refreshProcesses()
    }
    if (selection != null) {
        BackHandler(enabled = LocalPaneBackEnabled.current) { focus = null }
        key(selection.id, selection.child) {
            val task = selection.task
            val child = selection.child
            val thread = child?.let(threads::get)
            val targetSubagentId = resolveSubagentTargetId(selection)
            if (task != null && child != null) {
                LaunchedEffect(child) {
                    if (thread?.denied != true && shouldTriggerSubagentThreadLoad(thread)) load(task)
                }
            }
            if (paneControl != null && targetSubagentId != null && thread?.denied != true) {
                LaunchedEffect(paneControl, targetSubagentId, selection.active) {
                    paneControl.refreshTail(targetSubagentId)
                }
            }
            val tailSnapshot =
                if (paneControl != null && targetSubagentId != null) {
                    paneControl.tails[targetSubagentId]
                } else {
                    null
                }
            val mergedSummary = mergeSubagentSummaryWithTail(selection.detail, tailSnapshot)
            val canIntervene =
                paneControl != null &&
                    targetSubagentId != null &&
                    selection.active &&
                    thread?.denied != true
            val anchor = remember(child) { child?.let { controller.subagentScrollAnchor(profile, parent, it) } }
            val canRefreshThread = task != null && child != null
            val canRefreshTail = paneControl != null && targetSubagentId != null && thread?.denied != true
            SubagentThreadReader(
                p = LocalPalette.current,
                title = selection.title,
                messages = thread?.messages.orEmpty(),
                running = selection.active,
                loading = thread?.loading == true,
                hasMore = thread?.hasMore == true,
                onRefresh =
                    if (canRefreshThread || canRefreshTail) {
                        {
                            if (canRefreshThread && task != null) load(task)
                            if (canRefreshTail && paneControl != null && targetSubagentId != null) {
                                scope.launch { paneControl.refreshTail(targetSubagentId) }
                            }
                        }
                    } else {
                        null
                    },
                onDismiss = { focus = null },
                initialAnchorKey = anchor?.first,
                initialAnchorOffset = anchor?.second ?: 0,
                onAnchorChanged = { name, offset ->
                    if (child != null) controller.saveSubagentScrollAnchor(profile, parent, child, name, offset)
                },
                error = thread?.error,
                denied = thread?.denied == true,
                summary = mergedSummary,
                status = selection.status,
                onSteer =
                    if (canIntervene && paneControl != null && targetSubagentId != null) {
                        { text -> scope.launch { paneControl.steer(targetSubagentId, text) } }
                    } else {
                        null
                    },
                onInterrupt =
                    if (canIntervene && paneControl != null && targetSubagentId != null) {
                        { scope.launch { paneControl.interrupt(targetSubagentId) } }
                    } else {
                        null
                    },
                interventionBusy =
                    targetSubagentId != null &&
                        paneControl?.interventionBusyBySubagent?.get(targetSubagentId) == true,
                interventionFeedback =
                    targetSubagentId?.let { paneControl?.interventionFeedbackBySubagent?.get(it) },
            )
        }
        return
    }
    val processes = paneControl?.processes.orEmpty()
    val hasProcessFeedback = !paneControl?.processFeedback.isNullOrBlank()
    if (sessionActions == null &&
        activities.isEmpty() &&
        worktrees.isEmpty() &&
        processes.isEmpty() &&
        !hasProcessFeedback &&
        waits.isEmpty()
    ) {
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
            if (activities.isEmpty() && worktrees.isEmpty() && processes.isEmpty() && waits.isEmpty()) {
                item { Text("本会话还没有子代理记录", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        if (waits.isNotEmpty()) {
            item(key = "teammate-waits") {
                Column(
                    modifier = Modifier.fillMaxWidth().testTag("teammate-waits-section"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "队友回复等待  ${waits.size}",
                        Modifier.padding(start = 6.dp, top = 6.dp, bottom = 2.dp),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                    )
                    TeammateDeliveryWaitCard(
                        waits = waits,
                        onOpenTarget = onOpenTeammateTarget,
                    )
                }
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
                val targetId = resolveSubagentTargetId(row)
                val canInlineIntervene = row.active && paneControl != null && targetId != null
                val interventionExpanded = canInlineIntervene && expandedInterventionId == row.id
                val inlineFeedback = targetId?.let { paneControl?.interventionFeedbackBySubagent?.get(it) }
                Column(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                        .background(colors.surfaceContainerLow),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            Modifier.weight(1f).heightIn(min = HandTarget)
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
                            if (!interventionExpanded && !inlineFeedback.isNullOrBlank()) {
                                Text(
                                    inlineFeedback,
                                    Modifier.padding(horizontal = 6.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.primary,
                                )
                            }
                        }
                        if (canInlineIntervene) {
                            HermesButton(
                                text = if (interventionExpanded) "收起" else "干预",
                                style = HermesButtonStyle.Text,
                                onClick = {
                                    expandedInterventionId = if (interventionExpanded) null else row.id
                                },
                                modifier = Modifier.padding(end = 4.dp).testTag("subagent-inline-control-${row.id}"),
                            )
                        }
                    }
                    if (interventionExpanded && paneControl != null && targetId != null) {
                        SubagentInterventionBar(
                            busy = paneControl.interventionBusyBySubagent[targetId] == true,
                            feedback = inlineFeedback,
                            onSteer = { text -> scope.launch { paneControl.steer(targetId, text) } },
                            onInterrupt = { scope.launch { paneControl.interrupt(targetId) } },
                            modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                        )
                    }
                }
            }
        }
        if (paneControl != null &&
            !paneControl.processesUnsupported &&
            (processes.isNotEmpty() || hasProcessFeedback)
        ) {
            item(key = "background-processes") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    paneControl.processFeedback?.takeIf(String::isNotBlank)?.let { feedback ->
                        Text(
                            text = feedback,
                            modifier = Modifier.padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.primary,
                        )
                    }
                    if (processes.isNotEmpty()) {
                        BackgroundProcessControlList(
                            processes = processes,
                            busy = paneControl.processBusy || paneControl.processesLoading,
                            onKillProcess = { entry -> scope.launch { paneControl.killProcess(entry) } },
                            onStopAllProcesses = { scope.launch { paneControl.stopAllProcesses() } },
                        )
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
