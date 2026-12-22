package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Upstream `display.busy_input_mode` (`tui_gateway/methods_config_set.py:432`,
 * `tui_gateway/session_auto_continue.py:531`): controls how new input behaves while a turn is running.
 */
internal enum class BusyInputMode(
    val wire: String,
    val label: String,
    val description: String,
) {
    INTERRUPT(
        wire = "interrupt",
        label = "打断转向",
        description = "立即转向新指令（必要时先中断本轮并排队）。",
    ),
    QUEUE(
        wire = "queue",
        label = "排队等候",
        description = "加入当前会话 FIFO 队列，待本轮完成后按顺序执行。",
    ),
    STEER(
        wire = "steer",
        label = "插话引导",
        description = "在当前原子工具调用结束后将指令注入正在运行的轮次。",
    ),
    ;

    companion object {
        fun fromWire(raw: String?): BusyInputMode? {
            val clean = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wire == clean }
        }
    }
}

/**
 * Exact upstream mid-turn mode resolution (`tui_gateway/session_auto_continue.py:537-547`):
 * - Queue drains and goal continuations ALWAYS queue (never hijack a running turn).
 * - Quote replies ALWAYS queue (steer/redirect does not carry display reply metadata).
 * - Active context compression ALWAYS demotes steer/interrupt to queue so compaction is never aborted.
 */
internal fun resolveEffectiveBusyInputMode(
    configured: BusyInputMode,
    hasQuoteReply: Boolean = false,
    compressionInFlight: Boolean = false,
    isQueuedDrainOrGoalResume: Boolean = false,
): BusyInputMode {
    if (isQueuedDrainOrGoalResume) return BusyInputMode.QUEUE
    if (hasQuoteReply && configured != BusyInputMode.QUEUE) return BusyInputMode.QUEUE
    if (compressionInFlight && configured != BusyInputMode.QUEUE) return BusyInputMode.QUEUE
    return configured
}

internal interface BusyInputModeGateway {
    suspend fun read(profile: String?): BusyInputMode

    suspend fun save(
        mode: BusyInputMode,
        profile: String?,
    ): BusyInputMode
}

/**
 * Gateway WS `config.get`/`config.set` (`key = "busy"`) adapter matching
 * `tui_gateway/methods_config.py:293` and `tui_gateway/methods_config_set.py:276,432`.
 */
internal class GatewayBusyInputModeClient(
    private val rpc: suspend (method: String, params: JSONObject) -> JSONObject,
) : BusyInputModeGateway {
    override suspend fun read(profile: String?): BusyInputMode {
        val params =
            JSONObject().put("key", "busy").apply {
                val clean = profile?.trim()?.takeIf(String::isNotEmpty)
                if (clean != null) put("profile", clean)
            }
        val reply = rpc("config.get", params)
        return BusyInputMode.fromWire(reply.opt("value") as? String) ?: BusyInputMode.INTERRUPT
    }

    override suspend fun save(
        mode: BusyInputMode,
        profile: String?,
    ): BusyInputMode {
        val params =
            JSONObject()
                .put("key", "busy")
                .put("value", mode.wire)
                .apply {
                    val clean = profile?.trim()?.takeIf(String::isNotEmpty)
                    if (clean != null) put("profile", clean)
                }
        val reply = rpc("config.set", params)
        return BusyInputMode.fromWire(reply.opt("value") as? String) ?: mode
    }
}

internal fun buildBusyInputModeConfigPatch(
    mode: BusyInputMode,
    profile: String? = null,
): JSONObject {
    val display = JSONObject().put("busy_input_mode", mode.wire)
    return JSONObject()
        .put("config", JSONObject().put("display", display))
        .apply {
            val clean = profile?.trim()?.takeIf(String::isNotEmpty)
            if (clean != null) put("profile", clean)
        }
}

internal fun parseBusyInputModeFromConfig(json: JSONObject): BusyInputMode? {
    val display =
        json.optJSONObject("display")
            ?: json.optJSONObject("config")?.optJSONObject("display")
    return BusyInputMode.fromWire(display?.opt("busy_input_mode") as? String)
}

internal interface BusyModeStorage {
    fun getString(key: String): String?

    fun commitFields(fields: Map<String, Any?>): Boolean
}

internal class SharedPrefsBusyModeStorage(
    private val prefs: SharedPreferences,
) : BusyModeStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun commitFields(fields: Map<String, Any?>): Boolean = prefs.commitOrRestore(fields)
}

internal class InMemoryBusyModeStorage : BusyModeStorage {
    private val map = linkedMapOf<String, String>()

    override fun getString(key: String): String? = map[key]

    override fun commitFields(fields: Map<String, Any?>): Boolean {
        for ((k, v) in fields) {
            if (v == null) map.remove(k) else map[k] = v.toString()
        }
        return true
    }
}

internal class BusyInputModeStore(
    private val storage: BusyModeStorage,
) {
    constructor(context: Context, accountKey: String) : this(
        SharedPrefsBusyModeStorage(context.applicationContext.accountPreferences("busy_input_mode", accountKey)),
    )

    private fun key(profile: String?): String = "m:" + phoneTextDigest(profile?.trim().orEmpty().ifEmpty { "__default__" })

    fun load(profile: String? = null): BusyInputMode? = BusyInputMode.fromWire(storage.getString(key(profile)))

    fun save(
        mode: BusyInputMode,
        profile: String? = null,
    ): Boolean = storage.commitFields(mapOf(key(profile) to mode.wire))
}

internal interface QueueControlTransport {
    suspend fun resumeServerQueue(request: QueueResumeRequest): JSONObject

    suspend fun cancelServerRow(request: QueueCancelRequest): JSONObject

    suspend fun resolveUnknownRow(request: QueueResolveUnknownRequest): JSONObject

    suspend fun changeServerRow(change: QueueChange): JSONObject

    suspend fun executeStopStep(step: StopRpcStep): JSONObject
}

@Immutable
internal data class LocalQueuedEntry(
    val id: String,
    val text: String,
    val attachmentCount: Int = 0,
    val hasQuoteReply: Boolean = false,
)

@Immutable
internal data class QueueExecutionUiState(
    val busyInputMode: BusyInputMode = BusyInputMode.INTERRUPT,
    val busyModeSyncing: Boolean = false,
    val localPaused: Boolean = false,
    val serverHeld: Boolean = false,
    val hasLostUnknownRows: Boolean = false,
    val busyAction: Boolean = false,
    val error: String? = null,
) {
    val effectivePaused: Boolean get() = localPaused || serverHeld || hasLostUnknownRows
}

/**
 * Coordinates busy input mode (`display.busy_input_mode`), local + server queue pause/resume,
 * durable server hold release (`prompt.resume_queue`), single-item send-now while paused,
 * server row cancel/steer/replace/discard-lost, and 4-tier granular stop execution.
 */
internal class QueueExecutionController(
    private val modeStore: BusyInputModeStore,
    private val modeGateway: BusyInputModeGateway?,
    private val queueTransport: QueueControlTransport?,
    private val profile: String? = null,
) {
    var state by mutableStateOf(
        QueueExecutionUiState(
            busyInputMode = modeStore.load(profile) ?: BusyInputMode.INTERRUPT,
        ),
    )
        private set

    private var lastConfirmedMode: BusyInputMode = state.busyInputMode
    private var modeSequence: Long = 0L

    fun syncServerQueueState(serverQueue: ServerQueue?) {
        val held = serverQueue?.held == true
        val hasLost = serverQueue?.hasLostUnknownRows == true
        if (state.serverHeld != held || state.hasLostUnknownRows != hasLost) {
            state = state.copy(serverHeld = held, hasLostUnknownRows = hasLost)
        }
    }

    fun pauseLocalQueue() {
        state = state.copy(localPaused = true, error = null)
    }

    suspend fun refreshBusyMode(): BusyInputMode {
        val gateway = modeGateway ?: return state.busyInputMode
        val reqSeq = ++modeSequence
        state = state.copy(busyModeSyncing = true, error = null)
        return try {
            val fresh = gateway.read(profile)
            if (reqSeq == modeSequence) {
                lastConfirmedMode = fresh
                modeStore.save(fresh, profile)
                state = state.copy(busyInputMode = fresh, busyModeSyncing = false, error = null)
            }
            state.busyInputMode
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (reqSeq == modeSequence) {
                state = state.copy(busyModeSyncing = false, error = error.message ?: "无法读取繁忙输入模式")
            }
            state.busyInputMode
        } finally {
            if (reqSeq == modeSequence && state.busyModeSyncing) {
                state = state.copy(busyModeSyncing = false)
            }
        }
    }

    suspend fun updateBusyMode(mode: BusyInputMode): Boolean {
        val reqSeq = ++modeSequence
        val gateway = modeGateway
        if (gateway == null) {
            lastConfirmedMode = mode
            modeStore.save(mode, profile)
            state = state.copy(busyInputMode = mode, error = null)
            return true
        }
        state = state.copy(busyInputMode = mode, busyModeSyncing = true, error = null)
        return try {
            val confirmed = gateway.save(mode, profile)
            if (reqSeq == modeSequence) {
                lastConfirmedMode = confirmed
                modeStore.save(confirmed, profile)
                state = state.copy(busyInputMode = confirmed, busyModeSyncing = false, error = null)
            }
            true
        } catch (cancel: CancellationException) {
            if (reqSeq == modeSequence) {
                state = state.copy(busyInputMode = lastConfirmedMode, busyModeSyncing = false)
            }
            throw cancel
        } catch (error: Exception) {
            if (reqSeq == modeSequence) {
                state =
                    state.copy(
                        busyInputMode = lastConfirmedMode,
                        busyModeSyncing = false,
                        error = error.message ?: "切换繁忙输入模式失败，已恢复原设置",
                    )
            }
            false
        } finally {
            if (reqSeq == modeSequence && state.busyModeSyncing) {
                state = state.copy(busyModeSyncing = false)
            }
        }
    }

    /**
     * Releases a server durable hold (`prompt.resume_queue`) FIRST before unparking the local queue,
     * matching Desktop `discard-lost-prompt.ts::resumeParkedQueue` so a refused server release never
     * prematurely drains local items.
     */
    suspend fun resumeQueue(
        sessionId: String,
        serverQueue: ServerQueue?,
    ): Boolean {
        if (state.busyAction) return false
        if (serverQueue?.hasLostUnknownRows == true) {
            state = state.copy(error = "请先处理待核对（unknown）条目后再恢复队列")
            return false
        }
        if (serverQueue != null && serverQueue.held) {
            val transport =
                queueTransport ?: run {
                    state = state.copy(error = "当前未连接会话通道，无法恢复远端队列")
                    return false
                }
            val request = QueueResumeRequest(sessionId = sessionId, epoch = serverQueue.epoch)
            if (!serverQueue.acceptsResume(request)) {
                state = state.copy(error = "远端队列状态已变化，请刷新后重试")
                return false
            }
            state = state.copy(busyAction = true, error = null)
            return try {
                val reply = transport.resumeServerQueue(request)
                if (!request.acknowledged(reply)) {
                    state = state.copy(busyAction = false, error = "远端未确认解除队列暂停，请稍后重试")
                    false
                } else {
                    state = state.copy(busyAction = false, serverHeld = false, localPaused = false, error = null)
                    true
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                state = state.copy(busyAction = false, error = error.message ?: "解除远端队列暂停失败")
                false
            } finally {
                if (state.busyAction) {
                    state = state.copy(busyAction = false)
                }
            }
        }
        state = state.copy(localPaused = false, error = null)
        return true
    }

    /**
     * Runs ONE chosen local queued item immediately WITHOUT unpausing the rest of the paused queue.
     */
    suspend fun runSingleLocalItemNow(
        entryId: String,
        entries: List<LocalQueuedEntry>,
        dispatch: suspend (LocalQueuedEntry) -> Boolean,
    ): Boolean {
        if (state.busyAction) return false
        if (state.hasLostUnknownRows) {
            state = state.copy(error = "请先处理待核对（unknown）条目后再发送排队消息")
            return false
        }
        val target = entries.firstOrNull { it.id == entryId } ?: return false
        state = state.copy(busyAction = true, error = null)
        return try {
            val sent = dispatch(target)
            state =
                state.copy(
                    busyAction = false,
                    error = if (sent) null else "发送单条排队输入失败",
                )
            sent
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            state = state.copy(busyAction = false, error = error.message ?: "发送单条排队输入失败")
            false
        } finally {
            if (state.busyAction) {
                state = state.copy(busyAction = false)
            }
        }
    }

    suspend fun cancelServerRow(
        serverQueue: ServerQueue,
        admissionId: String,
    ): Boolean {
        if (state.busyAction) return false
        val transport = queueTransport ?: return false
        val request = QueueCancelRequest(serverQueue.sessionId, serverQueue.epoch, admissionId)
        if (!serverQueue.acceptsCancel(request)) return false
        state = state.copy(busyAction = true, error = null)
        return try {
            val reply = transport.cancelServerRow(request)
            val ok = request.acknowledged(reply)
            state = state.copy(busyAction = false, error = if (ok) null else "未能取消该排队条目")
            ok
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            state = state.copy(busyAction = false, error = error.message ?: "取消排队条目失败")
            false
        } finally {
            if (state.busyAction) {
                state = state.copy(busyAction = false)
            }
        }
    }

    suspend fun discardLostUnknownRow(
        serverQueue: ServerQueue,
        admissionId: String,
    ): Boolean {
        if (state.busyAction) return false
        val transport = queueTransport ?: return false
        val request = QueueResolveUnknownRequest(serverQueue.sessionId, serverQueue.epoch, admissionId)
        if (!serverQueue.acceptsResolveUnknown(request)) return false
        state = state.copy(busyAction = true, error = null)
        return try {
            val reply = transport.resolveUnknownRow(request)
            val ok = request.acknowledged(reply)
            state = state.copy(busyAction = false, error = if (ok) null else "未能确认丢弃待核对条目")
            ok
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            state = state.copy(busyAction = false, error = error.message ?: "处理待核对条目失败")
            false
        } finally {
            if (state.busyAction) {
                state = state.copy(busyAction = false)
            }
        }
    }

    suspend fun executeGranularStop(target: GranularStopTarget): Boolean {
        if (state.busyAction) return false
        val transport = queueTransport ?: return false
        if (target.steps.isEmpty()) return false
        state = state.copy(busyAction = true, error = null)
        return try {
            for ((index, step) in target.steps.withIndex()) {
                val reply = transport.executeStopStep(step)
                if (reply.has("error") || reply.hasReceiptError()) {
                    val msg =
                        if (index > 0) {
                            "前半步已执行，但「${step.method}」未获服务端确认，请核对运行状态"
                        } else {
                            "停止指令未获服务端确认，请核对运行状态"
                        }
                    state = state.copy(busyAction = false, error = msg)
                    return false
                }
            }
            state =
                state.copy(
                    busyAction = false,
                    localPaused = if (target.holdQueue) true else state.localPaused,
                    serverHeld = if (target.holdQueue) true else state.serverHeld,
                    error = null,
                )
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            state = state.copy(busyAction = false, error = error.message ?: "执行停止操作失败")
            false
        } finally {
            if (state.busyAction) {
                state = state.copy(busyAction = false)
            }
        }
    }
}

@Composable
internal fun BusyInputModePickerRow(
    selected: BusyInputMode,
    enabled: Boolean = true,
    onSelect: (BusyInputMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier.fillMaxWidth().testTag("busy-input-mode-picker"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "回复进行中发消息时",
            style = MaterialTheme.typography.labelLarge,
            color = scheme.onSurface,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (mode in BusyInputMode.entries) {
                HermesFilterChip(
                    label = mode.label,
                    selected = mode == selected,
                    enabled = enabled,
                    onClick = { onSelect(mode) },
                )
            }
        }
        Text(
            text = selected.description,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun QueueExecutionPanel(
    uiState: QueueExecutionUiState,
    serverQueue: ServerQueue?,
    localEntries: List<LocalQueuedEntry>,
    onPauseLocal: () -> Unit,
    onResumeQueue: () -> Unit,
    onRunSingleLocalNow: (LocalQueuedEntry) -> Unit,
    onRemoveLocal: (LocalQueuedEntry) -> Unit,
    onSteerServerRow: ((ServerQueueRow) -> Unit)? = null,
    onCancelServerRow: ((ServerQueueRow) -> Unit)? = null,
    onDiscardLostRow: ((ServerQueueRow) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val serverRows = serverQueue?.rows.orEmpty()
    val totalCount = serverRows.size + localEntries.size
    if (totalCount == 0 && !uiState.effectivePaused) return
    val scheme = MaterialTheme.colorScheme
    var expandedIds by remember { mutableStateOf(emptySet<String>()) }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = modifier.fillMaxWidth().testTag("queue-execution-panel"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (uiState.effectivePaused) "待发队列（已暂停 · $totalCount）" else "待发队列（$totalCount）",
                    style = MaterialTheme.typography.labelLarge.tabular(),
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (uiState.effectivePaused) {
                    HermesButton(
                        text = "继续队列",
                        style = HermesButtonStyle.Primary,
                        leadingIcon = AppIconName.Play,
                        enabled = !uiState.busyAction && !uiState.hasLostUnknownRows,
                        onClick = onResumeQueue,
                    )
                } else {
                    HermesButton(
                        text = "暂停队列",
                        style = HermesButtonStyle.Tonal,
                        enabled = !uiState.busyAction,
                        onClick = onPauseLocal,
                    )
                }
            }

            if (!uiState.error.isNullOrBlank()) {
                SettingsNoticeCard(text = uiState.error, tone = HermesBadgeTone.Danger)
            }

            for (row in serverRows) {
                val expanded = row.id in expandedIds
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = row.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurface,
                            maxLines = if (expanded) 10 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = row.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (row.isLostUnknown) scheme.error else scheme.onSurfaceVariant,
                        )
                    }
                    if (row.text.length > 100 || '\n' in row.text) {
                        HermesIconButton(
                            icon = if (expanded) AppIconName.ChevronDown else AppIconName.ChevronRight,
                            contentDescription = if (expanded) "收起内容" else "展开内容",
                            compact = true,
                            glyphSize = 16.dp,
                            onClick = {
                                expandedIds = if (expanded) expandedIds - row.id else expandedIds + row.id
                            },
                        )
                    }
                    if (row.isLostUnknown && onDiscardLostRow != null) {
                        TextButton(enabled = !uiState.busyAction, onClick = { onDiscardLostRow(row) }) {
                            Text("确认丢弃")
                        }
                    } else {
                        if (row.canSteer && onSteerServerRow != null) {
                            TextButton(enabled = !uiState.busyAction, onClick = { onSteerServerRow(row) }) {
                                Text("插话")
                            }
                        }
                        if (row.canCancel && onCancelServerRow != null) {
                            HermesIconButton(
                                icon = AppIconName.Close,
                                contentDescription = "取消排队条目",
                                compact = true,
                                enabled = !uiState.busyAction,
                                glyphSize = 16.dp,
                                onClick = { onCancelServerRow(row) },
                            )
                        }
                    }
                }
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.3f))
            }

            for (entry in localEntries) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (entry.attachmentCount > 0) "本机待发 · ${entry.attachmentCount} 个附件" else "本机待发",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    TextButton(enabled = !uiState.busyAction, onClick = { onRunSingleLocalNow(entry) }) {
                        Text("仅发此条")
                    }
                    HermesIconButton(
                        icon = AppIconName.Close,
                        contentDescription = "移除本机待发",
                        compact = true,
                        enabled = !uiState.busyAction,
                        glyphSize = 16.dp,
                        onClick = { onRemoveLocal(entry) },
                    )
                }
            }
        }
    }
}

/**
 * Explicit 4-tier stop selector sheet:
 * (1) Current turn only, (2) Entire goal/task, (3) Specific background process / all processes,
 * (4) Specific delegated subagent.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FourTierStopSheet(
    targets: List<GranularStopTarget>,
    busy: Boolean = false,
    onConfirmStop: (GranularStopTarget) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pendingConfirm by remember { mutableStateOf<GranularStopTarget?>(null) }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "选择停止范围",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
            if (targets.isEmpty()) {
                SettingsNoticeCard(text = "当前没有正在运行中的回复、目标、进程或子代理", tone = HermesBadgeTone.Neutral)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                    contentPadding = PaddingValues(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(targets, key = { it.id }) { target ->
                        val icon =
                            when (target.tier) {
                                StopGranularityTier.CURRENT_TURN -> AppIconName.Stop
                                StopGranularityTier.ENTIRE_GOAL_OR_TASK -> AppIconName.Shield
                                StopGranularityTier.BACKGROUND_PROCESS -> AppIconName.Terminal
                                StopGranularityTier.SPECIFIC_SUBAGENT -> AppIconName.Robot
                            }
                        HermesListRow(
                            title = target.title,
                            subtitle = target.subtitle,
                            enabled = !busy,
                            leadingContent = { AppIcon(icon, size = 18.dp, tint = scheme.error) },
                            onClick = {
                                if (target.requiresConfirmation) {
                                    pendingConfirm = target
                                } else {
                                    onConfirmStop(target)
                                    onDismiss()
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    val confirmTarget = pendingConfirm
    if (confirmTarget != null) {
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = scheme.surfaceContainerHigh,
            title = {
                Text(
                    text = confirmTarget.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
            },
            text = {
                Text(
                    text = confirmTarget.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConfirm = null
                        onConfirmStop(confirmTarget)
                        onDismiss()
                    },
                ) {
                    Text("确认停止", color = scheme.error)
                }
            },
        )
    }
}
