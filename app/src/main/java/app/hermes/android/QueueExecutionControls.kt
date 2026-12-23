package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
        description = "本轮完成后，按顺序处理新消息。",
    ),
    STEER(
        wire = "steer",
        label = "插话引导",
        description = "当前操作结束后，将新消息交给本轮任务。",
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
    private fun JSONObject.validBusyScope(profile: String?) =
        actionSignalsAgree() &&
            listOfNotNull(this, optJSONObject("ref")).all { part ->
                (!part.has("key") || part.opt("key") == "busy") &&
                    (!part.has("profile") || part.opt("profile") == profile) &&
                    (!part.has("value") || part.opt("value") == opt("value"))
            }

    override suspend fun read(profile: String?): BusyInputMode {
        val params =
            JSONObject().put("key", "busy").apply {
                val clean = profile?.trim()?.takeIf(String::isNotEmpty)
                if (clean != null) put("profile", clean)
            }
        val reply = rpc("config.get", params)
        if (!reply.validBusyScope(profile)) throw NativeTurnUnconfirmed()
        return BusyInputMode.fromWire(reply.opt("value") as? String) ?: throw NativeTurnUnconfirmed()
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
        if (!reply.validBusyScope(profile) ||
            reply.opt("key") != "busy" ||
            BusyInputMode.fromWire(reply.opt("value") as? String) != mode
        ) {
            throw NativeTurnUnconfirmed()
        }
        return mode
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

@Immutable
internal data class QueueExecutionUiState(
    val busyInputMode: BusyInputMode? = null,
    val confirmed: Boolean = false,
    val busyModeSyncing: Boolean = false,
    val error: String? = null,
)

/** Only the service preference lives here. Queue writes always use the attached session review. */
internal class QueueExecutionController(
    private val modeStore: BusyInputModeStore,
    private val modeGateway: BusyInputModeGateway,
    private val profile: String,
) {
    var state by mutableStateOf(
        QueueExecutionUiState(
            busyInputMode = modeStore.load(profile),
        ),
    )
        private set

    private var lastConfirmedMode: BusyInputMode? = state.busyInputMode
    private var modeSequence: Long = 0L

    suspend fun refreshBusyMode(): BusyInputMode? {
        if (state.busyModeSyncing) return state.busyInputMode
        val gateway = modeGateway
        val reqSeq = ++modeSequence
        state = state.copy(busyModeSyncing = true, error = null)
        return try {
            val fresh = gateway.read(profile)
            if (reqSeq == modeSequence) {
                lastConfirmedMode = fresh
                modeStore.save(fresh, profile)
                state = state.copy(busyInputMode = fresh, busyModeSyncing = false, confirmed = true, error = null)
            }
            state.busyInputMode
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (reqSeq == modeSequence) {
                state = state.copy(busyModeSyncing = false, confirmed = false, error = "未能读取服务端设置。请刷新。")
            }
            state.busyInputMode
        } finally {
            if (reqSeq == modeSequence && state.busyModeSyncing) {
                state = state.copy(busyModeSyncing = false)
            }
        }
    }

    suspend fun updateBusyMode(mode: BusyInputMode): Boolean {
        if (state.busyModeSyncing || !state.confirmed) return false
        val reqSeq = ++modeSequence
        val gateway = modeGateway
        state = state.copy(busyModeSyncing = true, error = null)
        return try {
            val confirmed = gateway.save(mode, profile)
            if (confirmed != mode || reqSeq != modeSequence) throw NativeTurnUnconfirmed()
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
                        confirmed = false,
                        error = "服务端未确认设置。请刷新后核对。",
                    )
            }
            false
        } finally {
            if (reqSeq == modeSequence && state.busyModeSyncing) {
                state = state.copy(busyModeSyncing = false)
            }
        }
    }
}

@Composable
internal fun BusyInputModePickerRow(
    selected: BusyInputMode?,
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
            text = "服务端收到新消息时",
            style = MaterialTheme.typography.labelLarge,
            color = scheme.onSurface,
        )
        androidx.compose.foundation.layout.FlowRow(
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
            text = selected?.description ?: "读取后可选择。",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun QueueExecutionPanel(
    session: SessionState,
    target: TaskLocation,
    route: Long,
    canSubmit: Boolean,
    server: ServerQueue?,
    serverReady: Boolean,
    busy: Boolean,
    notice: String?,
    onAction: (LocalQueueAction) -> Unit,
) {
    val queue = session.queue
    var confirm by remember(target, queue, route, server) { mutableStateOf<LocalQueueAction?>(null) }

    fun request(
        kind: LocalQueueOperation,
        entry: QueuedPrompt? = null,
    ) = LocalQueueAction(target, queue, kind, entry, route, server)
    val canSend = serverReady && server?.isPausedOrHeld != true && canSubmit
    SettingsControlSection("手机队列 · ${queue.entries.size}") {
        if (notice != null) Text(notice, color = MaterialTheme.colorScheme.primary)
        if (busy) Text("正在核对收件状态…")
        if (queue.entries.isEmpty()) {
            Text("没有等待发送的消息。")
        } else {
            if (queue.awaitingReview) {
                Text("请在输入框上方核对草稿和发送状态。")
            } else if (queue.paused && !canSend) {
                Text(
                    when {
                        server?.isPausedOrHeld == true -> "请先核对服务器队列。"
                        !serverReady && server == null -> "请先连接并查看服务器队列。"
                        !serverReady -> "请刷新服务器队列。"
                        else -> "请检查会话权限和连接。"
                    },
                )
            }
            val head = session.resumableQueueHead()
            val command = if (queue.paused) request(LocalQueueOperation.Continue, head) else request(LocalQueueOperation.Pause)
            TextButton(
                modifier = Modifier.testTag("queue.local.toggle"),
                enabled = !busy && command.matches(session) && (!command.sends || canSend),
                onClick = { if (command.sends) confirm = command else onAction(command) },
            ) { Text(if (queue.paused) "按顺序继续发送" else "暂停后续发送") }
            queue.entries.forEachIndexed { index, entry ->
                HorizontalDivider()
                var expanded by remember(entry) { mutableStateOf(false) }
                var overflow by remember(entry) { mutableStateOf(false) }
                Text(
                    text =
                        "${index + 1} · " +
                            when {
                                entry.uncertain -> "收件待核对"
                                entry.draftOnly -> "仅保留草稿"
                                queue.paused -> "已暂停"
                                else -> "等待发送"
                            },
                    style = MaterialTheme.typography.labelLarge,
                )
                if (entry.text.isNotBlank()) {
                    Text(
                        entry.text,
                        maxLines = if (expanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (!expanded) overflow = it.hasVisualOverflow },
                    )
                }
                val metadata =
                    listOfNotNull(
                        entry.attachments.takeIf { it.isNotEmpty() }?.let { "${it.size} 个附件" },
                        if (entry.reply != null) "回复消息" else null,
                        if (entry.references != null) "含会话引用" else null,
                    )
                if (metadata.isNotEmpty()) Text(metadata.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                androidx.compose.foundation.layout.FlowRow {
                    if (overflow || expanded) {
                        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "展开全文") }
                    }
                    if (queue.paused && entry.canClearWithQueue) {
                        val single = request(LocalQueueOperation.SendOne, entry)
                        TextButton(
                            modifier = Modifier.testTag("queue.local.single.$index"),
                            enabled =
                                canSend &&
                                    !busy &&
                                    single.matches(session) &&
                                    server?.running == null &&
                                    server?.rows.orEmpty().isEmpty() &&
                                    server?.hidden.orEmpty().isEmpty(),
                            onClick = { confirm = single },
                        ) { Text("只发这条") }
                    }
                    if (entry.canClearWithQueue) {
                        val remove = request(LocalQueueOperation.Remove, entry)
                        TextButton(
                            enabled = !busy && remove.matches(session),
                            onClick = { confirm = remove },
                        ) { Text("移除") }
                    }
                }
            }
        }
    }
    confirm?.let { choice ->
        val label =
            when (choice.operation) {
                LocalQueueOperation.SendOne -> "只发这条"
                LocalQueueOperation.Continue -> "按顺序继续发送"
                LocalQueueOperation.Remove -> "移除这条消息"
                LocalQueueOperation.Pause -> "暂停"
            }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("$label？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(listOf(target.owner.profile, session.displayTitle).joinToString(" · "))
                    when (choice.operation) {
                        LocalQueueOperation.SendOne -> Text("其余消息保持暂停。")
                        LocalQueueOperation.Continue -> Text("后续消息将按顺序发送。")
                        LocalQueueOperation.Remove -> Text("仅移除手机上的这条消息。")
                        else -> Unit
                    }
                    choice.entry?.let { item ->
                        Text(item.text)
                        item.attachments.forEach { Text(it.name) }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("queue.local.submit"),
                    enabled = !busy && choice.matches(session) && (!choice.sends || canSend && choice.route == route),
                    onClick = {
                        if (confirm === choice) {
                            confirm = null
                            onAction(choice)
                        }
                    },
                ) { Text(label) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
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
    owner: String = "",
    status: String? = null,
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
            if (owner.isNotBlank()) Text(owner, style = MaterialTheme.typography.bodyMedium)
            if (status != null) SettingsNoticeCard(text = status, tone = HermesBadgeTone.Neutral)
            if (targets.isEmpty()) {
                if (status == null) SettingsNoticeCard(text = "目前没有可停止的任务。", tone = HermesBadgeTone.Neutral)
                TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") }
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
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    val confirmTarget = pendingConfirm?.takeIf { current -> targets.any { it === current } }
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
                    },
                ) {
                    Text("确认停止", color = scheme.error)
                }
            },
        )
    }
}
