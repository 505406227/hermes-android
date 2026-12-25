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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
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
    val child: String? get() =
        task?.childSessionId?.takeIf(String::isNotBlank)
            ?: roster?.execution?.transcript?.takeIf(String::isNotBlank)

    fun transcriptSource(): Part.Subagent? {
        val transcript = child ?: return null
        task?.let { return if (it.childSessionId == transcript) it else it.copy(childSessionId = transcript) }
        val row = roster ?: return null
        val execution = row.execution ?: return null
        return SubagentInfo(
            row.subagentId,
            transcript,
            row.goal,
            0,
            0,
            row.model,
            row.status,
            "",
            delegationId = execution.delegation.orEmpty(),
            parentId = execution.parent.orEmpty(),
        ).toPart()
    }

    val detail: String get() =
        buildList {
            if (title.length > 16 && report == null) add(title)
            task?.let { part ->
                part.summary.takeIf(String::isNotBlank)?.let(::add)
                part.preview.takeIf(String::isNotBlank)?.let(::add)
                part.currentTool.takeIf(String::isNotBlank)?.let { add(if (active) "正在使用 $it" else "上次使用 $it") }
                part.outputTail.takeIf(String::isNotBlank)?.let(::add)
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
    val withheldReports = hashSetOf<String>()
    val current =
        roster
            .filter { item ->
                item.sessionId in owners &&
                    !denied(item.subagentId) &&
                    item.execution?.transcript?.let { it in owners || denied(it) } != true
            }.groupBy { it.subagentId }
            .mapNotNull { (id, candidates) ->
                candidates.singleOrNull()?.let { id to it }
            }.toMap()
    val consumed = hashSetOf<String>()

    fun add(part: Part.Subagent) {
        val source = part.sourceSubagentId.ifBlank { part.subagentId }
        if (denied(source) ||
            denied(part.subagentId) ||
            part.childSessionId?.let { it in owners || it.isNotBlank() && denied(it) } == true
        ) {
            if (part.delegationId.isNotBlank()) withheldReports.add(part.delegationId)
            return
        }
        val byId = "id:" + source
        val batch = part.delegationId.takeIf(String::isNotBlank)?.let { "batch:" + taskKey(it, part.taskIndex.toString()) }
        val key = batch ?: byId
        val earlier = tasks[key]?.task
        val collision =
            earlier != null &&
                (
                    !earlier.childSessionId.isNullOrBlank() &&
                        !part.childSessionId.isNullOrBlank() &&
                        earlier.childSessionId != part.childSessionId ||
                        earlier.sourceSubagentId.isNotBlank() &&
                        part.sourceSubagentId.isNotBlank() &&
                        earlier.sourceSubagentId != part.sourceSubagentId
                )
        val rowKey = if (collision) "task:" + taskKey(key, source, part.childSessionId) else key
        val match =
            (current[source] ?: current[part.subagentId])?.takeIf {
                it.execution == null || it.matchesTimeline(part) && (!part.isTerminalSubagent() || !it.controlEligible)
            }
        if (match != null) consumed.add(match.subagentId)
        val old = tasks[rowKey]?.task
        val item =
            when {
                old == null -> part
                old.isTerminalSubagent() && !part.isTerminalSubagent() -> old
                else ->
                    part.copy(
                        childSessionId = part.childSessionId?.takeIf(String::isNotBlank) ?: old.childSessionId,
                        goal = part.goal.ifBlank { old.goal },
                        summary = part.summary.ifBlank { old.summary },
                        outputTail = part.outputTail.ifBlank { old.outputTail },
                        filesRead = part.filesRead.ifEmpty { old.filesRead },
                        filesWritten = part.filesWritten.ifEmpty { old.filesWritten },
                        reasoning = part.reasoning.ifBlank { old.reasoning },
                        model = part.model ?: old.model,
                        toolCount = maxOf(part.toolCount, old.toolCount),
                    )
            }
        val status = if (item.isTerminalSubagent()) item.status else match?.status?.takeIf(String::isNotBlank) ?: item.status
        tasks[rowKey] =
            AgentActivity(
                rowKey,
                item.goal.ifBlank { match?.goal.orEmpty() }.ifBlank { "子代理任务" },
                subStateOf(status),
                item,
                match,
            )
    }

    fun record(part: Part.DelegationNotice) {
        val id =
            part.delegationId?.takeIf(String::isNotBlank)
                ?: java.util.UUID
                    .nameUUIDFromBytes(part.rawText.toByteArray())
                    .toString()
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
        if (id in withheldReports) continue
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
        val rowId = if ("id:$id" in tasks) "roster:$id" else "id:$id"
        tasks[rowId] =
            AgentActivity(
                rowId,
                item.goal.ifBlank { "子代理任务" },
                subStateOf(item.status),
                roster = item,
            )
    }
    return tasks.values
        .toList()
        .asReversed()
        .sortedByDescending { it.active }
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
        activity.task
            ?.sourceSubagentId
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: activity.task
                ?.subagentId
                ?.trim()
                ?.takeIf(String::isNotEmpty)
    return fromTask ?: activity.roster
        ?.subagentId
        ?.trim()
        ?.takeIf(String::isNotEmpty)
}

internal fun mergeSubagentSummaryWithTail(
    summary: String,
    tail: SubagentTailSnapshot?,
): String {
    val base = summary.trim()
    val liveTail =
        tail
            ?.takeIf { it.available }
            ?.text
            ?.let(::sanitizeFreeTextHostPaths)
            ?.trim()
            .orEmpty()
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
    private val retain: (SubagentRosterItem) -> () -> Boolean = { { true } },
    private val editors: SubagentEditors = SubagentEditors(),
    private val connected: (String) -> Boolean = { true },
) {
    private val guarded = client.withAvailability(connected).guarded(isCurrent)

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

    var children by mutableStateOf<List<ReviewedSubagent>>(emptyList())
        private set
    var rosterFeedback by mutableStateOf<String?>(null)
        private set
    var refreshing by mutableStateOf(false)
        private set
    private var revision = 0L
    val detachedDrafts get() = if (isCurrent()) editors.inactive(children) else emptyList()

    fun resolve(activity: AgentActivity): ReviewedSubagent? {
        if (!isCurrent()) return null
        val row = activity.roster ?: return null
        if (resolveSubagentTargetId(activity) != row.subagentId || activity.task?.let { !row.matchesTimeline(it) } == true) return null
        return children.singleOrNull { it.retained() && it.row.sameInstance(row) }
    }

    private fun publish(list: List<SubagentRosterItem>) {
        val visible =
            list.mapNotNull { row ->
                val retained = retain(row)
                if (row.execution == null || !retained()) null else editors.select(row, retained)
            }
        editors.prune(visible)
        children = visible
        rosterFeedback = if (list.any { it.execution == null }) "部分执行记录缺少启动时间。只能查看。" else null
    }

    suspend fun refreshChildren(): List<ReviewedSubagent> {
        if (!isCurrent()) return emptyList()
        val start = ++revision
        refreshing = true
        return try {
            if (!connected("subagent.list")) throw NativeTurnUnconfirmed()
            val rows = guarded.listChildren(profile, sessionId)
            if (!isCurrent() || start != revision) return emptyList()
            publish(rows)
            children
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isCurrent() && start == revision) {
                rosterFeedback =
                    if (isSubagentControlUnsupportedError(error)) {
                        "当前服务器无法核对子代理。只能查看。"
                    } else {
                        "未能核对子代理。检查连接后刷新。"
                    }
            }
            emptyList()
        } finally {
            if (start == revision) refreshing = false
        }
    }

    private fun owns(target: ReviewedSubagent): Boolean = isCurrent() && target.retained() && target in children

    private suspend fun verifiedClient(
        target: ReviewedSubagent,
        method: String,
    ): SubagentControlClient? {
        val shown = target.row
        val read = method == "subagent.tail"
        val steering = method == "subagent.steer"

        fun valid() =
            owns(target) &&
                shown.sameInstance(target.row) &&
                (read || shown.sameChild(target.row) && !target.interruptRequested && (!steering || target.row.acceptingSteer != false))
        if (!valid()) return null
        if (!connected("subagent.list") || !connected(method)) {
            if (read) {
                target.tailIssue = "暂时无法读取输出。请检查连接后刷新。"
            } else {
                target.feedback = "无法连接。请检查连接后重新核对。"
            }
            return null
        }
        val scoped = guarded.guarded(::valid)
        val latest = scoped.listChildren(profile, sessionId)
        val exact = latest.singleOrNull(shown::sameInstance)
        if (exact == null || !read && !exact.controlEligible || steering && exact.acceptingSteer == false) {
            if (isCurrent()) {
                ++revision
                refreshing = false
                publish(latest)
                rosterFeedback =
                    if (steering && exact?.acceptingSteer == false) {
                        "这个子代理暂不接受指令。"
                    } else {
                        "子代理已变化。请重新选择。"
                    }
            }
            return null
        }
        return scoped.guarded { connected(method) }.forChild(shown)
    }

    suspend fun refreshTail(target: ReviewedSubagent): SubagentTailSnapshot? {
        if (!owns(target) || target.readingTail) return null
        target.readingTail = true
        target.tailIssue = null
        return try {
            val tools = verifiedClient(target, "subagent.tail") ?: return null
            val snapshot = tools.tailSubagent(profile, sessionId, target.row.subagentId)
            if (!owns(target)) return null
            target.tail = snapshot
            snapshot
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (owns(target)) target.tailIssue = "无法读取实时输出。请刷新。"
            null
        } finally {
            target.readingTail = false
        }
    }

    suspend fun steer(
        target: ReviewedSubagent,
        input: String,
    ): SubagentSteerOutcome? {
        if (target.busy || input.isBlank() || input != target.draft || !owns(target)) return null
        target.busy = true
        target.feedback = null
        return try {
            val tools = verifiedClient(target, "subagent.steer") ?: return null
            val outcome = tools.steerSubagent(profile, sessionId, target.row.subagentId, input)
            if (!owns(target)) return null
            target.feedback = outcome.status.label
            if (outcome.status == SubagentSteerStatus.QUEUED && target.draft == input) target.draft = ""
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (owns(target)) {
                target.feedback =
                    if (isSubagentControlUnsupportedError(error)) {
                        "当前服务器暂不支持引导运行中的子代理"
                    } else {
                        "未确认指令是否送达。请先核对原任务。"
                    }
            }
            null
        } finally {
            target.busy = false
        }
    }

    suspend fun interrupt(target: ReviewedSubagent): SubagentInterruptOutcome? {
        if (target.busy || !owns(target) || target.interruptRequested) return null
        target.busy = true
        target.feedback = null
        return try {
            val tools = verifiedClient(target, "subagent.interrupt") ?: return null
            val outcome = tools.interruptSubagent(profile, sessionId, target.row.subagentId)
            if (!owns(target)) return null
            target.interruptRequested = outcome.found
            target.feedback = if (outcome.found) "已请求中断子代理" else "未找到该子代理。请刷新。"
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (owns(target)) {
                target.feedback =
                    if (isSubagentControlUnsupportedError(error)) {
                        "当前服务器暂不支持中断子代理"
                    } else {
                        "未确认中断结果。请刷新原任务。"
                    }
            }
            null
        } finally {
            target.busy = false
        }
    }

    suspend fun refreshProcesses(): List<BackgroundProcessEntry> {
        if (!isCurrent() || processesUnsupported || processesLoading || processBusy) return processes
        processesLoading = true
        return try {
            val loaded = guarded.listProcesses(profile, sessionId)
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
                    processFeedback = "无法读取进程。检查连接后刷新。"
                }
            }
            processes
        } finally {
            processesLoading = false
        }
    }

    suspend fun killProcess(entry: BackgroundProcessEntry): ProcessKillOutcome? {
        if (!isCurrent() || processBusy || processesLoading) return null
        if (!entry.canStop ||
            entry.ownerProfile != profile ||
            entry.sessionId != sessionId ||
            processes.none { it.sameProcess(entry) && it.canStop }
        ) {
            processFeedback = "进程已变化。请刷新后核对。"
            return null
        }
        processBusy = true
        processFeedback = null
        return try {
            val outcome = guarded.killProcess(profile, sessionId, entry, isCurrent) { processes = it }
            if (!isCurrent()) return null
            if (outcome == null) {
                processFeedback = "进程已变化。请核对列表。"
                return null
            }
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
                        "未确认终止结果。请刷新进程列表。"
                    }
            }
            null
        } finally {
            processBusy = false
        }
    }

    suspend fun stopAllProcesses(reviewed: List<BackgroundProcessEntry>): ProcessStopOutcome? {
        if (!isCurrent() || processBusy || processesLoading || reviewed.isEmpty()) return null
        if (reviewed.any { picked -> !picked.canStop || processes.none { it.canStop && it.sameProcess(picked) } }) {
            processFeedback = "进程已变化。请刷新后核对。"
            return null
        }
        processBusy = true
        processFeedback = null
        return try {
            val outcome = guarded.killSelectedProcesses(profile, sessionId, reviewed, isCurrent)
            if (!isCurrent()) return null
            processFeedback =
                when {
                    outcome.unconfirmed > 0 -> "已停止 ${outcome.killed} 个。另有 ${outcome.unconfirmed} 个结果待确认。"
                    outcome.alreadyExited > 0 -> "已停止 ${outcome.killed} 个。另有 ${outcome.alreadyExited} 个已退出。"
                    else -> "已停止 ${outcome.killed} 个后台进程"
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
                        "未确认停止结果。请刷新进程列表。"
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
            val reloaded = guarded.listProcesses(profile, sessionId)
            if (isCurrent()) processes = reloaded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep mutation feedback visible if follow-up refresh fails transiently.
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun SubagentHistoryPane(
    session: SessionState,
    access: TaskAccess,
    profile: String,
    roster: List<SubagentRosterItem>,
    worktrees: List<SafeWorktreeItem>,
    controller: SprintWorkspaceController,
    sessionActions: (@Composable () -> Unit)? = null,
    load: (Part.Subagent) -> Unit,
    page: suspend (String, Int) -> HistoryPage?,
    controlClient: SubagentControlClient? = LocalSubagentControlClient.current,
    onOpenTeammateTarget: ((TeammateDeliveryWait) -> Unit)? = LocalTeammateTargetOpener.current,
    request: SubagentReadingRequest? = null,
    consumeRequest: () -> Unit = {},
    btwExchanges: List<BtwExchange>? = null,
    onDismissBtw: ((String) -> Unit)? = null,
    backgroundTasks: List<BackgroundTaskItem>? = null,
    onDismissBackgroundTask: ((String) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val ready =
        !session.noMore &&
            !session.awaitingHistory &&
            !session.directoryOpening &&
            !session.historyRetrying &&
            session.historyError == null &&
            session.forkPreview.isEmpty()
    LaunchedEffect(session, session.historySessionId, profile, ready) {
        if (ready) completeParentHistory(session, page)
    }
    val live = session.live
    val parent = session.sessionId ?: session.key
    val controlSessionId = resolveSubagentControlSessionId(session)
    val revision = session.accessRevision
    val network by DeviceNetwork.state.collectAsStateWithLifecycle()
    val route = network.epoch
    val rosterStamp = roster.map { Triple(it.subagentId, it.execution, it.status) }
    val eventStamp = live?.parts?.filterIsInstance<Part.Subagent>()?.map { Triple(it.subagentId, it.delegationId, it.status) }
    val location = access.locate(session)
    val alive =
        remember(
            location,
            session,
            revision,
            profile,
            controlSessionId,
            controlClient,
            route,
            rosterStamp,
            eventStamp,
        ) { AtomicBoolean(true) }
    DisposableEffect(alive) {
        alive.set(true)
        onDispose { alive.set(false) }
    }
    val paneControl =
        remember(alive) {
            if (controlClient != null &&
                controlSessionId != null &&
                location != null &&
                location.owner.profile == profile &&
                !session.directoryViewOnly &&
                session.hostedRoomKey == null
            ) {
                val retained = controller.captureSessionRecheck(profile, setOf(controlSessionId))
                SubagentPaneControlController(
                    client = controlClient,
                    profile = profile,
                    sessionId = controlSessionId,
                    editors = session.subagentEditors.bind(location),
                    retain = { row -> controller.retainChild(profile, row) },
                    connected = { access.canReachTarget(location, it) },
                    isCurrent = {
                        alive.get() &&
                            retained() &&
                            route == access.routeEpoch &&
                            access.actionable(location) === session &&
                            session.accessRevision == revision &&
                            session.hostedRoomKey == null &&
                            session.botProfile == profile &&
                            resolveSubagentControlSessionId(session) == controlSessionId &&
                            !session.stale &&
                            !session.directoryViewOnly &&
                            !controller.isPhysicalSessionDenied(profile, controlSessionId)
                    },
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
    val rows =
        remember(messages, past, admission, watch, confirmed, notice) {
            subagentTimelineMessages(
                messages,
                past,
                admission,
                observationUnconfirmed = watch != null && watch != NativeSubagentWatchStatus.Following,
                confirmedTargets = confirmed,
                showUnanchored = true,
            ).withLiveDelegationNotice(notice)
        }
    val listed =
        paneControl
            ?.children
            .orEmpty()
            .filter { it.retained() }
            .map { it.row }
    val known = listed.mapTo(hashSetOf()) { it.subagentId }
    val entries =
        roster.filter { it.subagentId !in known && (it.ownerProfile == null || it.ownerProfile == profile) } +
            listed.map { item ->
                val source = roster.singleOrNull { item.matchesSummary(it) }
                if (source == null) item else item.copy(worktreeBranch = source.worktreeBranch, elapsedMs = source.elapsedMs)
            }
    val threads = controller.subagentThreadsFor(profile, parent)
    val activities =
        agentHistory(rows, live?.parts.orEmpty(), entries, owners) {
            controller.isPhysicalSessionDenied(profile, it) || threads[it]?.denied == true
        }
    val waits = controller.teammateWaits[profile].orEmpty()
    var focus by remember(session, profile, parent, revision) { mutableStateOf<SubagentFocus?>(null) }
    var stale by remember(session, profile, parent, revision) { mutableStateOf(false) }
    LaunchedEffect(request) {
        if (request != null) {
            val requested = request.find(activities)
            focus = requested?.focus()
            stale = requested == null
            consumeRequest()
        }
    }
    var expanded by remember(paneControl) { mutableStateOf<ReviewedSubagent?>(null) }
    val selection = activities.singleOrNull { focus?.matches(it) == true }
    val list = rememberLazyListState()
    if (focus != null && selection == null) {
        LaunchedEffect(focus) {
            stale = true
            focus = null
        }
    }
    val sidePanelOpenEpoch = LocalSidePanelOpenEpoch.current
    LaunchedEffect(paneControl, sidePanelOpenEpoch, rosterStamp, eventStamp) {
        paneControl?.refreshChildren()
    }
    LaunchedEffect(paneControl, sidePanelOpenEpoch, activities.size, roster.size) {
        paneControl?.refreshProcesses()
    }
    if (selection != null) {
        BackHandler(enabled = LocalPaneBackEnabled.current) { focus = null }
        key(selection.id, selection.child, focus, revision) {
            val task = selection.transcriptSource()
            val child = selection.child
            val thread = child?.let(threads::get)
            val target = paneControl?.resolve(selection)?.takeIf { focus?.execution == it.row.execution }
            if (task != null && child != null) {
                LaunchedEffect(child) {
                    if (thread?.denied != true && shouldTriggerSubagentThreadLoad(thread)) load(task)
                }
            }
            if (paneControl != null && target != null && thread?.denied != true) {
                LaunchedEffect(paneControl, target, selection.active) { paneControl.refreshTail(target) }
            }
            val mergedSummary = mergeSubagentSummaryWithTail(selection.detail, target?.tail)
            val anchor = remember(child) { child?.let { controller.subagentScrollAnchor(profile, parent, it) } }
            val canRefreshThread = task != null && child != null && thread?.denied != true
            val canRefreshTail = paneControl != null && target != null && thread?.denied != true
            SubagentThreadReader(
                p = LocalPalette.current,
                title = selection.title,
                messages = thread?.messages.orEmpty(),
                running = selection.active,
                loading = thread?.loading == true || target?.readingTail == true,
                hasMore = thread?.hasMore == true,
                onRefresh =
                    if (canRefreshThread || canRefreshTail) {
                        {
                            if (canRefreshThread && task != null) load(task)
                            if (canRefreshTail && paneControl != null && target != null) {
                                scope.launch { paneControl.refreshTail(target) }
                            }
                        }
                    } else {
                        null
                    },
                onDismiss = { focus = null },
                initialAnchorKey = anchor?.first,
                initialAnchorOffset = anchor?.second ?: 0,
                onAnchorChanged = { name, offset ->
                    if (child != null &&
                        access.resolve(location) === session &&
                        !controller.isPhysicalSessionDenied(profile, child) &&
                        controller.subagentThreadsFor(profile, parent)[child]?.denied != true
                    ) {
                        controller.saveSubagentScrollAnchor(profile, parent, child, name, offset)
                    }
                },
                error = thread?.error,
                denied = thread?.denied == true,
                summary = mergedSummary,
                status = selection.status,
                activity = selection,
                tailIssue = target?.tailIssue,
                intervention =
                    if (paneControl != null && target != null && target.row.controlEligible && thread?.denied != true) {
                        { SubagentInterventionBar(paneControl, target, scope) }
                    } else {
                        null
                    },
            )
        }
        return
    }
    val sideCards = LocalChatSideWorkspaceCards.current
    val resolvedBtw = btwExchanges ?: sideCards?.btwExchanges.orEmpty()
    val resolvedDismissBtw = onDismissBtw ?: sideCards?.onDismissBtw
    val resolvedBgTasks = backgroundTasks ?: sideCards?.backgroundTasks.orEmpty()
    val resolvedDismissBg = onDismissBackgroundTask ?: sideCards?.onDismissBackgroundTask
    val hasSideCards = resolvedBtw.isNotEmpty() || resolvedBgTasks.isNotEmpty()
    val loadingInitial = paneControl != null && (paneControl.refreshing || paneControl.processesLoading)
    val processes = paneControl?.processes.orEmpty()
    val hasProcessFeedback = !paneControl?.processFeedback.isNullOrBlank()
    val hasRosterFeedback = !paneControl?.rosterFeedback.isNullOrBlank()
    val isEmptyList =
        !hasSideCards &&
            activities.isEmpty() &&
            worktrees.isEmpty() &&
            processes.isEmpty() &&
            !hasProcessFeedback &&
            !hasRosterFeedback &&
            waits.isEmpty() &&
            paneControl?.detachedDrafts.orEmpty().isEmpty()
    if (paneControl == null && isEmptyList && !stale) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("本会话还没有子代理记录", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    val pullState = rememberPullToRefreshState()
    var manualRefreshing by remember(paneControl) { mutableStateOf(false) }

    fun triggerManualRefresh(): Boolean {
        val control = paneControl ?: return false
        if (manualRefreshing) return false
        manualRefreshing = true
        scope.launch {
            try {
                coroutineScope {
                    launch { control.refreshChildren() }
                    launch { control.refreshProcesses() }
                }
            } finally {
                manualRefreshing = false
            }
        }
        return true
    }

    val listContent: @Composable () -> Unit = {
        LazyColumn(
            state = list,
            modifier =
                Modifier
                    .fillMaxSize()
                    .testTag("agent-history")
                    .padding(horizontal = 14.dp)
                    .then(
                        if (paneControl != null) {
                            Modifier.semantics {
                                customActions =
                                    listOf(
                                        CustomAccessibilityAction("刷新子代理和进程", ::triggerManualRefresh),
                                    )
                            }
                        } else {
                            Modifier
                        },
                    ),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (hasSideCards) {
                item(key = "side-panel-workspace-cards") {
                    val p = LocalPalette.current
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("side-panel-workspace-cards"),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        resolvedBtw.forEach { exchange ->
                            BtwExchangeCard(
                                p = p,
                                exchange = exchange,
                                onDismiss = { resolvedDismissBtw?.invoke(exchange.cardId) },
                            )
                        }
                        resolvedBgTasks.forEach { bg ->
                            BackgroundTaskResultCard(
                                p = p,
                                item = bg,
                                onDismiss = { resolvedDismissBg?.invoke(bg.taskId) },
                            )
                        }
                    }
                }
            }
            if (stale) {
                item(key = "request-changed") { Text("子任务已变化。请重新选择。", style = MaterialTheme.typography.bodyMedium) }
            }
            paneControl?.rosterFeedback?.takeIf(String::isNotBlank)?.let { feedback ->
                item(key = "roster-feedback") {
                    Text(
                        text = feedback,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            if (isEmptyList) {
                if (loadingInitial) {
                    item(key = "loading-subagents") {
                        HermesShimmerList(
                            count = 3,
                            lines = 2,
                            showLeadingCircle = true,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                } else {
                    item(key = "empty-subagents") {
                        Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                "本会话还没有子代理记录",
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
            if (paneControl != null) {
                items(paneControl.detachedDrafts) { original ->
                    Column(Modifier.fillMaxWidth().padding(6.dp)) {
                        Text("原任务的指令草稿 · ${original.row.goal}", style = MaterialTheme.typography.labelMedium)
                        androidx.compose.foundation.text.selection
                            .SelectionContainer { Text(original.draft) }
                    }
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
                        fontWeight = FontWeight.SemiBold,
                        color = colors.primary,
                    )
                }
                items(section, key = { it.id }) { row ->
                    val target = paneControl?.resolve(row)
                    val canInlineIntervene = row.active && target?.row?.controlEligible == true
                    val interventionExpanded = canInlineIntervene && expanded === target
                    val inlineFeedback = target?.feedback
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .background(colors.surfaceContainerLow),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = HandTarget)
                                    .clickable(role = Role.Button, onClickLabel = "查看过程") {
                                        stale = false
                                        focus = row.focus()
                                    }.padding(horizontal = 8.dp, vertical = 9.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                AgentStatusLine(row.title, row.status)
                                val meta =
                                    listOfNotNull(
                                        (row.task?.model ?: row.roster?.model)?.takeIf(String::isNotBlank)?.let(::shortModelDisplayName),
                                        row.task
                                            ?.toolCount
                                            ?.takeIf { it > 0 }
                                            ?.let { "$it 次工具调用" },
                                        row.task
                                            ?.durationSeconds
                                            ?.takeIf { it > 0 }
                                            ?.let { "${it.toInt()} 秒" }
                                            ?: row.roster
                                                ?.elapsedMs
                                                ?.takeIf { it > 0 }
                                                ?.let { "${it / 1000} 秒" },
                                        row.roster
                                            ?.worktreeBranch
                                            ?.takeIf(String::isNotBlank)
                                            ?.let(::sanitizeWorktreeBranch),
                                    )
                                if (meta.isNotEmpty()) {
                                    Text(
                                        meta.joinToString(" · "),
                                        Modifier.padding(horizontal = 6.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                    )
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
                                        expanded = if (interventionExpanded) null else target
                                    },
                                    modifier = Modifier.padding(end = 4.dp).testTag("subagent-inline-control-${row.id}"),
                                )
                            }
                        }
                        if (interventionExpanded && paneControl != null && target != null) {
                            SubagentInterventionBar(
                                paneControl,
                                target,
                                scope,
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
                            key(paneControl) {
                                BackgroundProcessControlList(
                                    processes = processes,
                                    busy = paneControl.processBusy || paneControl.processesLoading,
                                    onKillProcess = { entry -> scope.launch { paneControl.killProcess(entry) } },
                                    onStopAllProcesses = { reviewed -> scope.launch { paneControl.stopAllProcesses(reviewed) } },
                                )
                            }
                        }
                    }
                }
            }
            items(worktrees) { wt ->
                HermesListRow(
                    title = sanitizeWorktreeBranch(wt.branch),
                    subtitle =
                        listOfNotNull(sanitizeWorktreeShortName(wt.repoShortName), wt.goal?.takeIf(String::isNotBlank))
                            .joinToString(" · ")
                            .ifBlank { "工作分支" },
                    icon = AppIconName.Tool,
                )
            }
        }
    }
    if (paneControl != null) {
        PullToRefreshBox(
            isRefreshing = manualRefreshing,
            onRefresh = { triggerManualRefresh() },
            state = pullState,
            modifier = Modifier.fillMaxSize(),
        ) { listContent() }
    } else {
        Box(Modifier.fillMaxSize()) { listContent() }
    }
}
