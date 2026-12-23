package app.hermes.android

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ParityCommandCenterRoute(
    api: Api,
    accountKey: String,
    activeProfile: String,
    onlyOwner: TaskOwner? = null,
    authorizedBots: List<Pair<String, String>>,
    sprint: SprintWorkspaceController,
    baseSnapshot: CommandCenterSnapshot,
    uiAuth: Int,
    access: TaskAccess,
    onRequestStop: (CommandCenterItem) -> Unit,
    onReview: (CommandCenterAction) -> Unit,
    onUnauthorized: (Int) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dashboard = remember(context) { DashboardSessions.get(context) }
    val local = baseSnapshot.localSlice ?: return
    val board =
        remember(
            api,
            access,
            uiAuth,
            onlyOwner,
            dashboard.account,
            dashboard.credentialRevision,
            dashboard.servers,
            local.owners,
            authorizedBots,
        ) {
            TaskBoard(api, dashboard, access, sprint, uiAuth)
        }
    val latestBoard by rememberUpdatedState(board)
    val observed = remember(board) { mutableStateMapOf<String, CommandCenterServerSlice>() }
    val results = remember(accountKey) { ResultInboxStore.get(context, accountKey) }
    val resultGeneration = results.generation
    val localRead =
        remember(accountKey) { CommandCenterReadStateStore(context.accountPreferences("command_center_read_state", accountKey)) }
    var refreshing by remember(board) { mutableStateOf(false) }
    var activeWrite by remember(board) { mutableStateOf<CommandCenterItem?>(null) }
    var receipt by remember(board) { mutableStateOf<TaskReceipt?>(null) }
    var marked by remember(board) { mutableStateOf<Pair<CommandCenterItem, Boolean>?>(null) }
    var switching by remember(board) { mutableStateOf<CommandCenterItem?>(null) }
    var checkedChildren by remember(board) { mutableStateOf(setOf<String>()) }
    var localMarks by remember(board) { mutableStateOf(localRead.markedReadIds() to localRead.markedUnreadIds()) }
    val primary = local.withObservations(observed[local.serverId], access::retains)
    val all = if (board.valid) listOf(primary) + observed.values.filterNot { it.serverId == local.serverId } else emptyList()
    val projected =
        remember(all, localMarks, onlyOwner) {
            val merged = CommandCenterAggregator.aggregate(all, markedReadIds = localMarks.first, markedUnreadIds = localMarks.second)
            if (onlyOwner == null) merged else merged.forAgent(onlyOwner)
        }
    val snapshot =
        projected.copy(
            items =
                projected.items.map { item ->
                    if (item.canStop && item.stopIdentity() in checkedChildren) item.copy(canStop = false) else item
                },
        )
    val latest by rememberUpdatedState(snapshot)

    fun current(item: CommandCenterItem): Boolean =
        latestBoard === board &&
            board.permits(item.source) &&
            latest.items.singleOrNull { it.id == item.id }?.matchesSelection(item) == true

    fun refresh() {
        if (!board.valid || refreshing || activeWrite != null) return
        refreshing = true
        scope.launch {
            try {
                board.refresh(local, authorizedBots.toMap(), onlyOwner) { slice ->
                    if (latestBoard === board && board.valid) observed[slice.serverId] = slice
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                receipt = TaskReceipt.Unconfirmed("部分任务未能更新。请检查连接后刷新。")
            } finally {
                refreshing = false
            }
        }
    }
    LaunchedEffect(board) { refresh() }

    fun write(
        item: CommandCenterItem,
        block: suspend () -> Unit,
    ) {
        if (activeWrite != null) return
        if (!current(item)) {
            receipt = TaskReceipt.Refused("目标已变化。请刷新后重试。")
            return
        }
        activeWrite = item
        marked = null
        receipt = null
        scope.launch {
            try {
                if (!current(item)) throw NativeTurnUnconfirmed()
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException && failure.httpCode == 401 && item.source.owner?.peerRevision == null) {
                    onUnauthorized(uiAuth)
                }
                receipt = TaskReceipt.Unconfirmed("未确认操作结果。请刷新原任务后核对。")
            } finally {
                activeWrite = null
            }
        }
    }

    fun mark(
        item: CommandCenterItem,
        read: Boolean,
    ) {
        if (!item.canMarkRead || item.unread != read) return
        if (refreshing && item.source.schedule != null) {
            receipt = TaskReceipt.Refused("正在更新收件箱。请稍后再操作。")
            return
        }
        write(item) {
            val source = item.source
            when {
                source.schedule != null -> {
                    val updated = board.markSchedule(source, read) { current(item) }
                    val server = observed[source.serverId]
                    if (server != null) observed[source.serverId] = server.replaceRead(source.schedule, updated)
                }
                source.result != null -> {
                    if (!results.markTaskRead(source.result, read, resultGeneration)) throw NativeTurnUnconfirmed()
                }
                else -> {
                    localMarks = localRead.setRead(item.id, read)
                    if (item.id !in (if (read) localMarks.first else localMarks.second)) throw NativeTurnUnconfirmed()
                }
            }
            marked = item to read
            receipt = TaskReceipt.Completed(if (read) "已标为已读。" else "已标为未读。")
        }
    }

    val undo =
        marked?.let { (previous, read) ->
            val revised =
                previous.source.copy(
                    schedule = previous.source.schedule?.copy(unread = !read),
                    result = previous.source.result?.copy(unread = !read),
                )
            snapshot.items.singleOrNull { it.id == previous.id && it.source == revised && it.unread != read && it.canMarkRead }
        }
    CommandCenterScreen(
        snapshot = snapshot,
        title = onlyOwner?.let { "@${it.profile} 的任务" } ?: "指挥中心",
        refreshing = refreshing,
        onRefresh = ::refresh,
        onBack = onBack,
        receipt = if (activeWrite != null) "正在核对原任务…" else receipt?.message,
        onUndo =
            undo?.let {
                {
                    marked = null
                    mark(it, it.unread)
                }
            },
        onAction = action@{ action ->
            val item = action.item
            if (!current(item)) {
                receipt = TaskReceipt.Refused("任务已变化。请刷新后查看。")
                return@action
            }
            when (val target = resolveCommandCenterActionTarget(action, local.serverId, activeProfile)) {
                is CommandCenterActionRoute.OpenPrimarySession, CommandCenterActionRoute.OpenArtifacts -> {
                    if (action is CommandCenterAction.ContinueTask && item.source.schedule != null) {
                        write(item) {
                            board.validateContinuation(item.source) { current(item) }
                            if (current(item)) onReview(action)
                        }
                    } else {
                        onReview(action)
                    }
                }
                is CommandCenterActionRoute.SwitchPeerServer -> switching = item
                is CommandCenterActionRoute.StopPrimaryTurn -> if (item.canStop) onRequestStop(item)
                is CommandCenterActionRoute.StopPrimarySubagent,
                is CommandCenterActionRoute.StopPrimaryProcess,
                is CommandCenterActionRoute.StopPeerSubagent,
                is CommandCenterActionRoute.StopPeerProcess,
                -> {
                    if (!item.canStop || item.stopIdentity() in checkedChildren) return@action
                    write(item) {
                        val key = item.stopIdentity()
                        checkedChildren = checkedChildren + key
                        val result = board.stopChild(item) { current(item) }
                        receipt = result
                        if (result is TaskReceipt.Refused) checkedChildren = checkedChildren - key
                    }
                }
                is CommandCenterActionRoute.SwitchPeerBeforeStop -> switching = item
                is CommandCenterActionRoute.MarkRead -> mark(item, target.read)
                CommandCenterActionRoute.NoOp -> receipt = TaskReceipt.Refused("缺少原任务标识。请刷新后核对。")
            }
        },
    )
    switching?.let { item ->
        val source = item.source
        AlertDialog(
            onDismissRequest = { switching = null },
            title = { Text("切换到原服务器？") },
            text = { Text("${source.breadcrumb}\n${item.title}\n切换后可在原对话中核对和处理。") },
            dismissButton = { TextButton(onClick = { switching = null }) { Text("留在这里") } },
            confirmButton = {
                TextButton(
                    enabled = current(item) && activeWrite == null,
                    onClick = {
                        switching = null
                        write(item) {
                            board.enterPeer(source) { current(item) }?.let { receipt = TaskReceipt.Refused(it) }
                        }
                    },
                ) { Text("切换并进入对话") }
            },
        )
    }
}

private fun CommandCenterItem.stopIdentity() =
    taskKey(
        id,
        source.child?.startedAtEpochMs?.toString(),
        source.process?.startedAt,
        source.process?.pid?.toString(),
        source.process?.startedEpochMs?.toString(),
        source.process?.startedStamp,
        source.owner?.grant?.toString(),
        source.child?.execution?.startedAt,
        source.child?.execution?.delegation,
        source.child?.execution?.transcript,
        source.child
            ?.execution
            ?.generation
            ?.toString(),
        source.location?.admission,
        source.location?.generation?.toString(),
    )
