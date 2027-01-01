package app.hermes.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Entry points are scoped to the active conversation. Selecting a source only changes the draft. */
internal class ConversationReferences(
    val session: SessionState,
    val target: ReferenceTarget?,
    private val access: ReferenceAccess,
    private val current: () -> Boolean,
    private val unauthorized: () -> Unit,
    private val openSource: (String, String) -> Unit,
) {
    var picker by mutableStateOf(false)
    var initial by mutableStateOf<String?>(null)
    var preview by mutableStateOf<SessionReference?>(null)

    class Opening(
        val selection: ReferenceSelection,
        val item: SessionReference,
    )

    var opening by mutableStateOf<Opening?>(null)
        private set
    val visible: Boolean get() = picker || preview != null || opening != null

    fun show(id: String? = null) {
        if (target == null || !current()) return
        initial = id
        picker = true
    }

    fun readable(
        selection: ReferenceSelection,
        item: SessionReference,
    ): Boolean = selection.target == target && access.allowed(selection.copy(items = listOf(item)))

    fun active() = current()

    fun remove(id: String?) {
        if (!current() || session.preparingPhonePrompt) return
        val queue = session.queue
        val next = if (id == null) null else queue.draftReferences?.without(id)
        session.saveComposer(queue.copy(draftReferences = next))
    }

    fun onError(error: Exception) {
        if (error is ApiException && error.httpCode == 401) unauthorized()
    }

    fun open(
        selection: ReferenceSelection,
        item: SessionReference,
    ) {
        if (current() && opening == null && readable(selection, item)) opening = Opening(selection, item)
    }

    suspend fun resolve(request: Opening) {
        val item = request.item
        try {
            val destination = target ?: return
            if (opening !== request || !current()) return
            access.check(request.selection.copy(items = listOf(item)), destination, opening = true)
            currentCoroutineContext().ensureActive()
            if (opening !== request || !current()) return
            if (item.excerpt == null) openSource(destination.profile, item.id) else preview = item
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            onError(error)
            if (current()) session.queueNotice = "原会话暂不可访问"
        } finally {
            if (opening === request) opening = null
        }
    }

    suspend fun insert(
        selection: ReferenceSelection,
        original: ReferenceSelection?,
    ): Boolean {
        val destination = target ?: return false
        access.check(selection, destination)
        currentCoroutineContext().ensureActive()
        if (!current() ||
            !picker ||
            session.preparingPhonePrompt ||
            session.queue.draftReferences != original
        ) {
            return false
        }
        return session.saveComposer(session.queue.copy(draftReferences = selection))
    }
}

@Composable
internal fun rememberBoundConversationReferences(
    referenceAccess: ReferenceAccess,
    state: ChatState,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    toolsEditable: Boolean,
    chatContracts: Map<String, NativeChatContract>,
    navigation: MobileNavigation,
    uiAuth: Int,
    minimal: Boolean,
    taskAccess: TaskAccess,
    sessionNavigation: SessionNavigationCoordinator,
    access: RootSessionAccessPolicy,
    handle401: (Int) -> Unit,
): Pair<ReferenceTarget?, ConversationReferences> {
    val destination =
        if (currentRoom == null &&
            toolsEditable &&
            session.botProfile in access.verifiedRoutes &&
            chatContracts[session.botProfile] != NativeChatContract.PlainDesktop
        ) {
            session.referenceDestination(state.directory)
        } else {
            null
        }
    val controls =
        remember(
            referenceAccess,
            session,
            destination,
            uiAuth,
            minimal,
            session.historyEpoch,
            session.accessRevision,
            session.botProfile?.let(taskAccess::owner),
        ) {
            val binding = TimelineLocation(session.key, null).boundTo(session)
            val authority = taskAccess.locate(session)
            ConversationReferences(
                session,
                destination,
                referenceAccess,
                current = {
                    state.logged &&
                        state.authGeneration == uiAuth &&
                        navigation.page == HomePage.Chat &&
                        navigation.workspace == null &&
                        state.current === session &&
                        binding.belongsTo(session) &&
                        taskAccess.resolve(authority) === session &&
                        access.canEditTarget(session) &&
                        (destination == null || session.referenceDestination(state.directory) == destination)
                },
                unauthorized = { handle401(uiAuth) },
                openSource = { owner, id ->
                    if (access.canDisplayProfile(owner) && !taskAccess.sessionHidden(owner, id)) {
                        sessionNavigation.openWorkspaceSession(id, profile = owner)
                    }
                },
            )
        }
    if (!minimal) ReferenceDialogs(controls, referenceAccess)
    return destination to controls
}

@Composable
internal fun ReferenceDialogs(
    controls: ConversationReferences,
    access: ReferenceAccess,
) {
    // The row can be replaced when a turn settles or an older page arrives. Keep the check with its conversation.
    controls.opening?.let { request ->
        LaunchedEffect(controls, request) { controls.resolve(request) }
    }
    val preview = controls.preview
    if (preview?.excerpt != null && controls.active()) {
        AlertDialog(
            onDismissRequest = { controls.preview = null },
            title = { Text(preview.title) },
            text = {
                LazyColumn(Modifier.heightIn(max = 384.dp)) {
                    item { Text(preview.excerpt.question) }
                    item { Text(preview.excerpt.answer, Modifier.padding(top = 12.dp)) }
                }
            },
            confirmButton = { TextButton(onClick = { controls.preview = null }) { Text("关闭") } },
        )
    }
    if (controls.picker && controls.target != null && controls.active()) {
        key(controls, controls.target) { ReferencePicker(controls, access, controls.target) }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ReferencePicker(
    controls: ConversationReferences,
    access: ReferenceAccess,
    target: ReferenceTarget,
) {
    val original = remember { controls.session.queue.draftReferences }
    var items by remember { mutableStateOf(original?.items.orEmpty()) }
    var choosing by remember { mutableStateOf(controls.initial) }
    var options by remember { mutableStateOf<ReferenceOptions?>(null) }
    var history by remember(choosing) { mutableStateOf<ReferenceTail?>(null) }
    var loadOlder by remember(choosing) { mutableIntStateOf(0) }
    var reading by remember(choosing) { mutableStateOf(false) }
    val turns = remember(history) { history?.excerpts()?.asReversed() }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val rows =
        access.rows(target).filter {
            it.storedSessionId != target.key(target.session) &&
                it.storedSessionId in options?.keys.orEmpty()
        }
    val chosen = rows.singleOrNull { it.storedSessionId.rawSessionId() == choosing }
    val close = { controls.picker = false }
    val focus = choosing
    LaunchedEffect(target, focus, retry, loadOlder) {
        error = null
        reading = true
        try {
            if (options == null || focus == null) options = access.options(target)
            if (focus != null && controls.active()) {
                val next = access.excerpts(target, focus, history)
                if (controls.active()) history = next
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Exception) {
            controls.onError(problem)
            error = "无法核实项目或对话。请检查连接和访问权限。"
        } finally {
            reading = false
        }
    }

    fun select(
        row: DirectorySession,
        excerpt: ReferenceExcerpt?,
    ) {
        val id = row.storedSessionId.rawSessionId()
        val next = SessionReference(id, row.title, excerpt)
        items = if (items.any { it.id == id }) items.map { if (it.id == id) next else it } else items + next
        choosing = null
        error = null
    }

    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (focus == null) "引用会话" else "摘录问答") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val catalog = options
                if (error != null) {
                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                    TextButton(
                        onClick = {
                            if (focus != null) history = null
                            retry++
                        },
                    ) { Text(if (focus == null) "重试" else "重新读取") }
                }
                if (catalog == null || focus != null && turns == null) {
                    if (error == null) Text("正在核实来源…")
                } else if (focus != null) {
                    if (chosen == null) {
                        Text("该会话已不在当前项目中")
                    } else {
                        Text(chosen.title, style = MaterialTheme.typography.titleSmall)
                        if (catalog.search) {
                            TextButton(onClick = { select(chosen, null) }, enabled = !saving) { Text("改为引用会话") }
                        }
                        if (turns.orEmpty().isEmpty()) Text("已载入的消息中没有完整问答。")
                        LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(turns.orEmpty(), key = { it.questionId }) { turn ->
                                Surface(
                                    onClick = { select(chosen, turn) },
                                    enabled = !saving,
                                    shape = MaterialTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                        Text(turn.question, style = MaterialTheme.typography.titleSmall)
                                        Text(turn.answer, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                            if (history?.more == true) {
                                item {
                                    TextButton(onClick = { loadOlder++ }, enabled = !reading && !saving) {
                                        Text(if (reading) "正在读取…" else "查看更早的问答")
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        if (catalog.search) {
                            "引用会附上所选会话的编号。摘录会把选中的问答原文一起发送。"
                        } else {
                            "未确认此会话可用检索工具，可以摘录问答。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (rows.isEmpty()) Text("同一项目下没有其他可读私聊")
                    LazyColumn(Modifier.heightIn(max = 348.dp)) {
                        items(rows, key = { it.storedSessionId }) { row ->
                            val id = row.storedSessionId.rawSessionId()
                            val saved = items.singleOrNull { it.id == id }
                            Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                                Text(row.title, style = MaterialTheme.typography.titleSmall)
                                Text(id, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (saved != null) {
                                        TextButton(onClick = { items = items.filterNot { it.id == id } }, enabled = !saving) {
                                            Text(if (saved.excerpt == null) "移除引用" else "移除摘录")
                                        }
                                    } else if (catalog.search) {
                                        TextButton(onClick = { select(row, null) }, enabled = !saving) { Text("引用") }
                                    }
                                    TextButton(onClick = { choosing = id }, enabled = !saving) { Text("摘录问答") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (focus == null) {
                TextButton(
                    enabled = !saving && !reading && options != null && items.isNotEmpty() && items != original?.items,
                    onClick = {
                        saving = true
                        val selection = ReferenceSelection(target, items)
                        scope.launch {
                            try {
                                if (controls.insert(selection, original)) close() else error = "草稿已变化，请重新选择"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (problem: Exception) {
                                controls.onError(problem)
                                error = "未加入草稿，请核实来源和权限"
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) {
                    Text(
                        if (saving) {
                            "正在核实…"
                        } else if (items.isEmpty()) {
                            "加入草稿"
                        } else {
                            "加入草稿（${items.size}）"
                        },
                    )
                }
            } else {
                TextButton(onClick = { choosing = null }) { Text("返回列表") }
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("取消") } },
    )
}

internal fun SessionState.canMutateDraftReferences(): Boolean =
    !forkQuarantined &&
        !directoryViewOnly &&
        !previewUnavailable &&
        writePolicy.canWrite

@Composable
internal fun ReferenceDraftBar(
    controls: ConversationReferences,
    canMutate: () -> Boolean = { controls.session.canMutateDraftReferences() },
) {
    val selection = controls.session.queue.draftReferences ?: return
    val editable = !controls.session.preparingPhonePrompt
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (selection.valid) {
            items(selection.items, key = { it.id }) { source ->
                val allowed = controls.readable(selection, source)
                val label = if (source.excerpt == null) "引用" else "摘录"
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (allowed) "$label · ${source.title}" else "来源待核实",
                            Modifier
                                .widthIn(max = 224.dp)
                                .clickable(enabled = editable && allowed) {
                                    if (canMutate()) controls.show(source.id)
                                }.padding(start = 12.dp, top = 12.dp, bottom = 12.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        TextButton(
                            onClick = { if (canMutate()) controls.remove(source.id) },
                            modifier = Modifier.semantics { contentDescription = if (allowed) "移除${source.title}" else "移除引用" },
                            enabled = editable,
                        ) { Text("×") }
                    }
                }
            }
        } else {
            item { TextButton(enabled = editable, onClick = { if (canMutate()) controls.remove(null) }) { Text("引用已损坏，点此移除") } }
        }
    }
}

@Composable
internal fun SentReferenceRows(
    sent: SentReferences,
    controls: ConversationReferences,
) {
    val selection = sent.evidence.selection
    selection.items.forEach { item ->
        val available = controls.readable(selection, item)
        val via = if (item.excerpt == null) "引用" else "摘录"
        val label = if (available) "$via · ${item.title}" else "原会话暂不可用"
        Row(
            modifier =
                Modifier
                    .clickable(enabled = available && controls.opening == null) { controls.open(selection, item) }
                    .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                Modifier.weight(1f, fill = false),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            if (available && item.excerpt == null && item.id in sent.evidence.read) {
                Text(
                    "已查阅",
                    Modifier.padding(start = 10.dp),
                    color = LocalPalette.current.success,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}
