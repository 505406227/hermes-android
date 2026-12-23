package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class TaskStopRequest(
    val origin: NavigationOrigin,
    val location: TaskLocation?,
    val item: CommandCenterItem? = null,
)

private data class StopInventory(
    val goal: SessionGoalSnapshot? = null,
    val processes: List<BackgroundProcessEntry> = emptyList(),
    val children: List<SubagentRosterItem> = emptyList(),
    val retainedChildren: Map<String, () -> Boolean> = emptyMap(),
    val warning: String? = null,
)

private const val CHANGED = "任务或权限已变化。请重新打开原任务。"
private const val UNVERIFIED = "未确认停止结果。请先核对原任务的状态。"

/** Dispatch only the requested tier. A goal pause is a prerequisite, never a second interrupt. */
internal suspend fun performTargetStop(
    choice: GranularStopTarget,
    current: () -> Boolean,
    running: Boolean,
    pauseGoal: suspend () -> Boolean,
    interrupt: () -> TaskReceipt,
    stopChild: suspend (String) -> TaskReceipt,
    stopProcesses: suspend (String?) -> TaskReceipt,
): TaskReceipt {
    if (!current()) return TaskReceipt.Refused(CHANGED)
    return when (choice.tier) {
        StopGranularityTier.CURRENT_TURN -> if (running) interrupt() else TaskReceipt.Refused(CHANGED)
        StopGranularityTier.ENTIRE_GOAL_OR_TASK -> {
            if (!pauseGoal()) return TaskReceipt.Unconfirmed(UNVERIFIED)
            if (!running) return TaskReceipt.Completed("目标已暂停。")
            if (!current()) return TaskReceipt.Unconfirmed("目标已暂停。请核对当前轮次。")
            val receipt = interrupt()
            val message = "目标已暂停。${receipt.message}"
            when (receipt) {
                is TaskReceipt.Completed -> TaskReceipt.Completed(message)
                is TaskReceipt.Acknowledged -> TaskReceipt.Acknowledged(message)
                else -> TaskReceipt.Unconfirmed(message)
            }
        }
        StopGranularityTier.SPECIFIC_SUBAGENT -> {
            val id = choice.targetEntityId?.takeIf(String::isNotBlank) ?: return TaskReceipt.Refused(CHANGED)
            stopChild(id)
        }
        StopGranularityTier.BACKGROUND_PROCESS -> stopProcesses(choice.targetEntityId)
    }
}

/** Scope every lookup to the reviewed parent. A missing process/child is never a request to stop its parent. */
private class StopSelection(
    val target: TaskLocation,
    val source: CommandCenterSource?,
    val access: TaskAccess,
    val sprint: SprintWorkspaceController,
    val tools: SubagentControlClient,
    val stopTurn: (TaskLocation) -> TaskReceipt,
) {
    private val route = access.routeEpoch
    private val profile = target.owner.profile
    private val sid = target.sessionId.orEmpty()
    private val session = access.actionable(target)
    private val connection = session?.live?.native?.connection
    private val childOnly = source?.subagentId != null
    private val processOnly = source?.processId != null

    fun current(): Boolean =
        access.routeEpoch == route &&
            session != null &&
            access.actionable(target) === session &&
            connection === session.live?.native?.connection &&
            (
                source == null ||
                    source.owner == target.owner &&
                    source.profile == profile &&
                    source.sessionId.orEmpty() == sid &&
                    source.serverId.trimEnd('/') == target.owner.server.trimEnd('/') &&
                    source.requestId == null &&
                    source.schedule == null &&
                    !(childOnly && processOnly) &&
                    (childOnly || processOnly || source.location == target)
            )

    private fun verify() {
        if (!current()) throw NativeTurnUnconfirmed()
    }

    private val scoped = tools.guarded(::current)

    private suspend fun children(): List<SubagentRosterItem> =
        scoped.listChildren(profile, sid).filter { it.controlEligible && sprint.retainChild(profile, it)() }

    private suspend fun goal(change: GoalChange? = null): SessionGoalSnapshot? {
        val owner = session ?: return null
        verify()
        if (change == null) return access.inspectGoal(target, ::current)
        return sprint.withAttachedAuthoritySession(
            owner,
            profile,
            true,
            target.owner.login,
            target.owner.profileEpoch,
            target.sessionEpoch,
            beforeAttach = ::verify,
        ) { handle ->
            verify()
            val epoch = handle.attached.snapshot.nativeText("replay_epoch")
            if (handle.attached.sessionId != sid ||
                epoch.isBlank() ||
                !target.replayEpoch.isNullOrBlank() &&
                epoch != target.replayEpoch
            ) {
                throw NativeTurnUnconfirmed()
            }
            val answer = handle.connection.call("session.control.read", JSONObject().put("session_id", sid), ::verify)
            verify()
            if (!answer.matchesActionOwner(profile, sid) || !answer.actionSignalsAgree()) throw NativeTurnUnconfirmed()
            val current = answer.sessionGoal(epoch)
            if (current == null || current != change.before || current.goal?.status != "active" || current.revision.isBlank()) {
                throw NativeTurnUnconfirmed()
            }
            val result = handle.connection.call("session.control", change.params(sid), ::verify)
            verify()
            val updated = result.sessionGoal(epoch)
            if (!result.matchesActionOwner(profile, sid) || !result.actionSignalsAgree() || !change.acknowledged(updated)) {
                throw NativeTurnUnconfirmed()
            }
            updated
        }
    }

    suspend fun load(): StopInventory {
        if (sid.isBlank() || !current() || source != null && !childOnly && !processOnly) return StopInventory()
        val warnings = mutableListOf<String>()

        suspend fun <T> read(
            name: String,
            run: suspend () -> T,
        ): T? =
            try {
                verify()
                run()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                warnings += name
                null
            }
        val processes = if (childOnly) emptyList() else read("进程") { scoped.listProcesses(profile, sid) }.orEmpty()
        val jobs =
            processes.filter { process ->
                process.canStop &&
                    (
                        !processOnly ||
                            source?.processId == process.processId &&
                            source.process?.sameProcess(process) == true
                    )
            }
        val agents =
            if (processOnly) {
                emptyList()
            } else {
                read("子代理") { children() }.orEmpty().filter { child ->
                    !childOnly || source?.subagentId == child.subagentId && source.child?.let(child::matchesSummary) == true
                }
            }
        val objective =
            if (source != null || connection?.contract == NativeChatContract.PlainDesktop) null else read("目标") { goal() }
        val warning =
            when {
                warnings.isNotEmpty() -> "未能核对${warnings.joinToString("、")}。请检查连接。"
                childOnly && agents.isEmpty() || processOnly && jobs.isEmpty() -> CHANGED
                !processOnly && processes.any { !it.isExited && !it.canStop } -> "部分进程信息不全。只能停止已核对的进程。"
                else -> null
            }
        return StopInventory(objective, jobs, agents, agents.associate { it.subagentId to sprint.retainChild(profile, it) }, warning)
    }

    fun choices(
        inventory: StopInventory,
        running: Boolean,
    ): List<GranularStopTarget> =
        buildGranularStopTargets(
            sessionId = sid.ifBlank { target.sessionKey },
            turnRunning = !childOnly && !processOnly && running,
            executionGeneration = target.generation,
            holdQueueOnTurnStop = sprint.serverQueueSupportsHold[target.sessionKey] == true,
            activeGoal = inventory.goal,
            activeProcesses = inventory.processes.map { ActiveStopProcess(it.processId, it.command) },
            activeSubagents = inventory.children.map { ActiveStopSubagent(it.subagentId, it.goal, it.status) },
        )

    suspend fun submit(
        choice: GranularStopTarget,
        inventory: StopInventory,
    ): TaskReceipt {
        if (!current()) return TaskReceipt.Refused(CHANGED)
        return try {
            performTargetStop(
                choice,
                ::current,
                running = target.startedAt != null,
                pauseGoal = {
                    val original = inventory.goal
                    original != null &&
                        original.revision == choice.targetEntityId &&
                        goal(GoalChange(original, GoalAction.Pause))?.goal?.status == "paused"
                },
                interrupt = { stopTurn(target) },
                stopChild = childStop@{ id ->
                    val child =
                        inventory.children.singleOrNull { it.subagentId == id }
                            ?: return@childStop TaskReceipt.Refused(CHANGED)
                    val retained = inventory.retainedChildren[id] ?: return@childStop TaskReceipt.Refused(CHANGED)
                    if (!retained() || children().count(child::sameChild) != 1) return@childStop TaskReceipt.Refused(CHANGED)
                    val reply = scoped.guarded(retained).forChild(child).interruptSubagent(profile, sid, child.subagentId)
                    if (!current()) {
                        TaskReceipt.Unconfirmed(UNVERIFIED)
                    } else if (reply.found) {
                        TaskReceipt.Acknowledged("已送达停止请求。请等待子代理结束。")
                    } else {
                        TaskReceipt.Refused("未找到这个子代理。请刷新任务。")
                    }
                },
                stopProcesses = processStop@{ id ->
                    val picked = inventory.processes.filter { id == null || id == it.processId }
                    if (picked.isEmpty() || id != null && picked.size != 1 || processOnly && id == null) {
                        return@processStop TaskReceipt.Refused(CHANGED)
                    }
                    val outcome = scoped.killSelectedProcesses(profile, sid, picked, ::current)
                    val text = "已结束 ${outcome.killed} 个进程，已退出 ${outcome.alreadyExited} 个。"
                    if (outcome.unconfirmed > 0) {
                        TaskReceipt.Unconfirmed("${text}另有 ${outcome.unconfirmed} 个待核对。")
                    } else {
                        TaskReceipt.Completed(text)
                    }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TaskReceipt.Unconfirmed(UNVERIFIED)
        }
    }
}

@Composable
internal fun TargetStopSheet(
    request: TaskStopRequest,
    access: TaskAccess,
    sprint: SprintWorkspaceController,
    tools: SubagentControlClient,
    stopTurn: (TaskLocation) -> TaskReceipt,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val target = request.location
    val owner = access.actionable(target)
    var inventory by remember(request) { mutableStateOf(StopInventory()) }
    var loading by remember(request) { mutableStateOf(true) }
    val gate = remember(request) { TaskActionGate() }
    val busy = gate.busy
    var receipt by remember(request) { mutableStateOf<TaskReceipt?>(null) }
    val selection =
        remember(request, access) {
            target?.let { StopSelection(it, request.item?.source, access, sprint, tools, stopTurn) }
        }
    val active = selection?.current() == true
    val running = owner?.live?.let { owner.canRequestStop(it) } == true
    LaunchedEffect(selection) {
        try {
            if (active && selection != null) inventory = selection.load()
        } finally {
            loading = false
        }
    }
    val options =
        remember(selection, active, inventory, running) {
            if (active && selection != null) selection.choices(inventory, running) else emptyList()
        }
    val pending = owner?.feedback?.pendingStop()?.text
    val message =
        when {
            receipt != null -> pending ?: receipt?.message
            !active -> CHANGED
            busy -> "正在核对并提交…"
            loading -> "正在核对目标、进程和子代理…"
            else -> inventory.warning ?: pending
        }
    FourTierStopSheet(
        owner = if (active) listOfNotNull(target?.owner?.server, owner?.botProfile, owner?.displayTitle).joinToString(" · ") else "",
        status = message,
        targets = if (receipt == null) options else emptyList(),
        busy = busy,
        onConfirmStop = submit@{ option ->
            if (busy || receipt != null || selection == null || options.none { it === option }) return@submit
            val reviewed = inventory
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                if (receipt == null && !gate.busy) receipt = gate.run { selection.submit(option, reviewed) }
            }
        },
        onDismiss = onDismiss,
    )
}
