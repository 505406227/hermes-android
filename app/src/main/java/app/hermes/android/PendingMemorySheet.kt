package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class PendingMemoryOpKind(
    val label: String,
) {
    APPROVE("批准"),
    DISCARD("丢弃"),
}

internal data class PendingMemoryUnverifiedOp(
    val id: String,
    val kind: PendingMemoryOpKind,
    val seq: Int,
)

internal data class PendingMemoryQueueSnapshot(
    val items: List<PendingMemoryItem> = emptyList(),
    val itemErrors: Map<String, String> = emptyMap(),
    val warnings: List<String> = emptyList(),
    val unverifiedOps: Map<String, PendingMemoryUnverifiedOp> = emptyMap(),
    val actionNotice: String? = null,
    val actionError: String? = null,
    val resyncSeq: Int = 0,
    val mutationSeq: Int = 0,
) {
    fun blockedIds(attempted: Collection<String>): Set<String> = attempted.filterTo(LinkedHashSet()) { it in unverifiedOps }
}

internal data class PendingMemoryQueueReconcileResult(
    val state: PendingMemoryQueueSnapshot,
    val shouldRefreshMemoryBody: Boolean,
    val pendingCount: Int,
)

internal fun recordPendingMemoryUnknownOutcome(
    state: PendingMemoryQueueSnapshot,
    opSeq: Int,
    attempted: Set<String>,
    kind: PendingMemoryOpKind,
): PendingMemoryQueueSnapshot? {
    if (opSeq != state.resyncSeq) return null
    val nextUnverified = LinkedHashMap(state.unverifiedOps)
    val nextErrors = LinkedHashMap(state.itemErrors)
    for (id in attempted) {
        nextUnverified[id] = PendingMemoryUnverifiedOp(id = id, kind = kind, seq = opSeq)
        nextErrors[id] = "${kind.label}结果未确认，请先点击刷新核对原记录（核对期间禁止重复提交）。"
    }
    return state.copy(
        unverifiedOps = nextUnverified,
        itemErrors = nextErrors,
        actionNotice = null,
        actionError = "操作结果未确认，请点击「刷新」核对原待审记录与记忆正文（不会自动重试）。",
    )
}

internal fun reconcilePendingMemoryQueueFetch(
    state: PendingMemoryQueueSnapshot,
    requestSeq: Int,
    fetchedItems: List<PendingMemoryItem>,
): PendingMemoryQueueReconcileResult? {
    if (requestSeq != state.resyncSeq) return null
    if (state.unverifiedOps.isEmpty()) {
        return PendingMemoryQueueReconcileResult(
            state = state.copy(items = fetchedItems),
            shouldRefreshMemoryBody = false,
            pendingCount = fetchedItems.size,
        )
    }
    val fetchedIds = fetchedItems.mapTo(HashSet()) { it.id }
    val stillPresent = state.unverifiedOps.values.filter { it.id in fetchedIds }
    val missingFromQueue = state.unverifiedOps.values.filter { it.id !in fetchedIds }
    val nextErrors = LinkedHashMap(state.itemErrors)
    missingFromQueue.forEach { nextErrors.remove(it.id) }
    stillPresent.forEach { op ->
        nextErrors[op.id] = "核对结果：原记录仍在待审队列中，上次${op.kind.label}未确认生效，请确认后再手动重试。"
    }
    val errorSummary =
        buildList {
            if (missingFromQueue.isNotEmpty()) {
                val label = missingFromQueue.joinToString("、") { "${it.id}（${it.kind.label}）" }
                add("原记录 $label 已不在待审队列中，仅凭消失无法确认是否已生效，已同步刷新记忆正文与数量，请人工核对。")
            }
            if (stillPresent.isNotEmpty()) {
                val label = stillPresent.joinToString("、") { it.id }
                add("原记录 $label 仍在待审队列中（未自动重发），请确认后手动重试。")
            }
        }.joinToString("\n")
    return PendingMemoryQueueReconcileResult(
        state =
            state.copy(
                items = fetchedItems,
                itemErrors = nextErrors,
                unverifiedOps = emptyMap(),
                actionNotice = null,
                actionError = errorSummary.ifBlank { state.actionError },
            ),
        shouldRefreshMemoryBody = true,
        pendingCount = fetchedItems.size,
    )
}

internal fun applyPendingMemoryMutationOutcome(
    state: PendingMemoryQueueSnapshot,
    opSeq: Int,
    attempted: Set<String>,
    kind: PendingMemoryOpKind,
    ok: Boolean,
    count: Int,
    failed: List<PendingMemoryFailure>,
    warnings: List<String>,
    remaining: Int,
): PendingMemoryQueueSnapshot? {
    if (opSeq != state.resyncSeq) return null
    val failedMap = failed.associate { it.id to it.error }
    val knownSucceeded = attempted - failedMap.keys
    val alreadyHandledNoOp = ok && failed.isEmpty() && count == 0
    val exactCountVerified = count > 0 && count >= knownSucceeded.size && knownSucceeded.isNotEmpty()
    val canDropConfirmed = !alreadyHandledNoOp && exactCountVerified && (ok || failed.isNotEmpty())
    val partialCountShort = count in 1 until knownSucceeded.size
    val nextItems = if (canDropConfirmed) state.items.filterNot { it.id in knownSucceeded } else state.items
    val nextErrors =
        if (canDropConfirmed) {
            (state.itemErrors - knownSucceeded) + failedMap
        } else {
            state.itemErrors + failedMap
        }
    val noticeText =
        if (ok && failed.isEmpty() && count > 0 && !partialCountShort) {
            "已${kind.label} $count 项待审写入，剩余 $remaining 项。"
        } else {
            null
        }
    val errorText =
        when {
            alreadyHandledNoOp ->
                "本次未实际${kind.label}任何记录（返回 0 项），可能已由其他客户端处理，已触发刷新核对当前队列与记忆正文。"
            partialCountShort && failed.isEmpty() ->
                "服务端仅确认${kind.label} $count / ${knownSucceeded.size} 项，已保留当前列表等待刷新核对，请勿重复提交。"
            ok && failed.isEmpty() -> null
            failed.isNotEmpty() ->
                if (kind == PendingMemoryOpKind.APPROVE) {
                    "已批准 $count 项，${failed.size} 项失败并保留待审。"
                } else {
                    "已丢弃 $count 项，${failed.size} 项未能丢弃。"
                }
            else ->
                if (kind == PendingMemoryOpKind.APPROVE) {
                    "服务端未确认批准成功（已应用 $count 项），请核对刷新后的待审队列。"
                } else {
                    "服务端未确认丢弃成功（已丢弃 $count 项），请核对刷新后的待审队列。"
                }
        }
    return state.copy(
        items = nextItems,
        itemErrors = nextErrors,
        warnings = if (kind == PendingMemoryOpKind.APPROVE) warnings else emptyList(),
        unverifiedOps = state.unverifiedOps - attempted,
        actionNotice = noticeText,
        actionError = errorText,
    )
}

internal fun applyPendingMemoryBodyRefreshFailure(state: PendingMemoryQueueSnapshot): PendingMemoryQueueSnapshot {
    val warning = "记忆正文同步刷新失败，显示内容可能尚未与服务端一致；请手动刷新记忆页核对（不会自动重试）。"
    val existing = state.warnings
    return if (warning in existing) state else state.copy(warnings = existing + warning)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PendingMemoryReviewSheet(
    profile: String,
    client: MemoryEditorClient,
    onApplied: () -> Unit,
    onRemainingChanged: (Int) -> Unit,
    onLegacyPendingCommand: () -> Unit,
    onAccessDenied: () -> Unit,
    onDismiss: () -> Unit,
    onRefreshMemoryBody: (suspend () -> Boolean)? = null,
) {
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    var loading by remember(profile, client) { mutableStateOf(false) }
    var busy by remember(profile, client) { mutableStateOf(false) }
    val sheetState =
        rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { !busy || it != SheetValue.Hidden },
        )
    var legacyRuntime by remember(profile, client) { mutableStateOf(false) }
    var queueState by remember(profile, client) { mutableStateOf(PendingMemoryQueueSnapshot()) }
    var confirmMixedApprove by remember(profile, client) { mutableStateOf<PendingMemoryItem?>(null) }
    var confirmBatchApproveIds by remember(profile, client) { mutableStateOf<Pair<List<String>, List<String>>?>(null) }
    var confirmBatchDiscardIds by remember(profile, client) { mutableStateOf<List<String>?>(null) }

    fun clearOnAccessDenied() {
        queueState = PendingMemoryQueueSnapshot(resyncSeq = queueState.resyncSeq + 1, mutationSeq = queueState.mutationSeq + 1)
        loading = false
        busy = false
        confirmMixedApprove = null
        confirmBatchApproveIds = null
        confirmBatchDiscardIds = null
        onDismiss()
        onAccessDenied()
    }

    suspend fun syncMemoryBody() {
        val reporter = onRefreshMemoryBody
        if (reporter != null) {
            val synced = reporter()
            if (!synced) {
                queueState = applyPendingMemoryBodyRefreshFailure(queueState)
            }
        } else {
            onApplied()
        }
    }

    fun fetchQueue(preserveMessages: Boolean) {
        val requestSeq = queueState.resyncSeq + 1
        loading = true
        legacyRuntime = false
        queueState =
            if (!preserveMessages) {
                queueState.copy(
                    resyncSeq = requestSeq,
                    actionError = null,
                    actionNotice = null,
                    warnings = emptyList(),
                    itemErrors = if (queueState.unverifiedOps.isEmpty()) emptyMap() else queueState.itemErrors,
                )
            } else {
                queueState.copy(resyncSeq = requestSeq)
            }
        scope.launch {
            try {
                val queue = client.getPendingMemoryWrites(profile)
                val reconciled = reconcilePendingMemoryQueueFetch(queueState, requestSeq, queue.items) ?: return@launch
                queueState = reconciled.state
                onRemainingChanged(reconciled.pendingCount)
                if (reconciled.shouldRefreshMemoryBody) syncMemoryBody()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (requestSeq != queueState.resyncSeq) return@launch
                if (err.isMemoryAccessDenied()) {
                    clearOnAccessDenied()
                } else if (err is ApiException && (err.httpCode == 404 || err.httpCode == 405)) {
                    legacyRuntime = true
                    queueState = queueState.copy(items = emptyList())
                } else {
                    val errText =
                        if (queueState.unverifiedOps.isNotEmpty()) {
                            val idsLabel = queueState.unverifiedOps.keys.joinToString("、")
                            "未能核对原待审记录（$idsLabel），请稍后点击「刷新」重试核对（核对期间禁止重复提交）。"
                        } else {
                            err.message ?: "读取待审记忆队列失败"
                        }
                    queueState = queueState.copy(actionError = errText)
                }
            } finally {
                if (requestSeq == queueState.resyncSeq) loading = false
            }
        }
    }

    fun approveTargets(
        targetId: String,
        scopedIds: List<String>?,
    ) {
        if (busy) return
        val attempted = scopedIds?.toSet() ?: setOf(targetId)
        val blocked = queueState.blockedIds(attempted)
        if (blocked.isNotEmpty()) {
            queueState =
                queueState.copy(
                    actionError = "记录 ${blocked.joinToString("、")} 上次结果尚未核对，禁止重复提交；请先点击刷新核对队列与记忆正文。",
                )
            return
        }
        val opSeq = queueState.resyncSeq + 1
        val mSeq = queueState.mutationSeq + 1
        loading = false
        busy = true
        queueState =
            queueState.copy(
                resyncSeq = opSeq,
                mutationSeq = mSeq,
                actionError = null,
                actionNotice = null,
                warnings = emptyList(),
            )
        scope.launch {
            try {
                val outcome = client.approvePendingMemory(profile, targetId, ids = scopedIds)
                val updated =
                    applyPendingMemoryMutationOutcome(
                        state = queueState,
                        opSeq = opSeq,
                        attempted = attempted,
                        kind = PendingMemoryOpKind.APPROVE,
                        ok = outcome.ok,
                        count = outcome.applied,
                        failed = outcome.failed,
                        warnings = outcome.warnings,
                        remaining = outcome.remaining,
                    ) ?: return@launch
                queueState = updated
                onRemainingChanged(outcome.remaining)
                if (outcome.applied > 0 || (outcome.ok && outcome.failed.isEmpty())) syncMemoryBody()
                fetchQueue(preserveMessages = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (opSeq != queueState.resyncSeq) return@launch
                if (err.isMemoryAccessDenied()) {
                    clearOnAccessDenied()
                } else if (isUncertainMemoryNodeMutationError(err)) {
                    queueState =
                        recordPendingMemoryUnknownOutcome(
                            state = queueState,
                            opSeq = opSeq,
                            attempted = attempted,
                            kind = PendingMemoryOpKind.APPROVE,
                        ) ?: return@launch
                    fetchQueue(preserveMessages = true)
                } else {
                    queueState = queueState.copy(actionError = err.message ?: "批准待审写入失败")
                }
            } finally {
                if (mSeq == queueState.mutationSeq) busy = false
            }
        }
    }

    fun discardTargets(
        targetId: String,
        scopedIds: List<String>?,
    ) {
        if (busy) return
        val attempted = scopedIds?.toSet() ?: setOf(targetId)
        val blocked = queueState.blockedIds(attempted)
        if (blocked.isNotEmpty()) {
            queueState =
                queueState.copy(
                    actionError = "记录 ${blocked.joinToString("、")} 上次结果尚未核对，禁止重复提交；请先点击刷新核对队列与记忆正文。",
                )
            return
        }
        val opSeq = queueState.resyncSeq + 1
        val mSeq = queueState.mutationSeq + 1
        loading = false
        busy = true
        queueState =
            queueState.copy(
                resyncSeq = opSeq,
                mutationSeq = mSeq,
                actionError = null,
                actionNotice = null,
                warnings = emptyList(),
            )
        scope.launch {
            try {
                val outcome = client.discardPendingMemory(profile, targetId, ids = scopedIds)
                val updated =
                    applyPendingMemoryMutationOutcome(
                        state = queueState,
                        opSeq = opSeq,
                        attempted = attempted,
                        kind = PendingMemoryOpKind.DISCARD,
                        ok = outcome.ok,
                        count = outcome.discarded,
                        failed = outcome.failed,
                        warnings = emptyList(),
                        remaining = outcome.remaining,
                    ) ?: return@launch
                queueState = updated
                onRemainingChanged(outcome.remaining)
                fetchQueue(preserveMessages = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (opSeq != queueState.resyncSeq) return@launch
                if (err.isMemoryAccessDenied()) {
                    clearOnAccessDenied()
                } else if (isUncertainMemoryNodeMutationError(err)) {
                    queueState =
                        recordPendingMemoryUnknownOutcome(
                            state = queueState,
                            opSeq = opSeq,
                            attempted = attempted,
                            kind = PendingMemoryOpKind.DISCARD,
                        ) ?: return@launch
                    fetchQueue(preserveMessages = true)
                } else {
                    queueState = queueState.copy(actionError = err.message ?: "丢弃待审写入失败")
                }
            } finally {
                if (mSeq == queueState.mutationSeq) busy = false
            }
        }
    }

    LaunchedEffect(profile, client) { fetchQueue(preserveMessages = false) }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
    ) {
        SelfAppControlGuard.ProtectScreen()
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag("pending-memory-sheet"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "待审记忆写入",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    enabled = !loading && !busy,
                    onClick = { fetchQueue(preserveMessages = false) },
                ) {
                    Text("刷新")
                }
                TextButton(enabled = !busy, onClick = { if (!busy) onDismiss() }) {
                    Text("关闭")
                }
            }

            if (queueState.warnings.isNotEmpty()) {
                HermesStateBanner(
                    title = "服务端提示（请核对）：\n${queueState.warnings.joinToString("\n")}",
                    tone = HermesStateTone.Warn,
                )
            }
            queueState.actionError?.let {
                HermesStateBanner(title = it, tone = HermesStateTone.Error)
            }
            queueState.actionNotice?.let {
                SettingsNoticeCard(it, tone = HermesBadgeTone.Success)
            }

            when {
                loading && queueState.items.isEmpty() -> {
                    HermesShimmerList(count = 2, lines = 2)
                }
                legacyRuntime -> {
                    HermesStateBanner(
                        title = "当前服务端暂不支持结构化待审记忆队列（需 v1.1.2+），请先用 /memory pending 查看。",
                        tone = HermesStateTone.Warn,
                    )
                    HermesButton(
                        text = "发送或复制 /memory pending",
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onLegacyPendingCommand,
                    )
                }
                queueState.items.isEmpty() -> {
                    SettingsNoticeCard("当前没有待审记忆写入。")
                }
                else -> {
                    val items = queueState.items
                    val approvableItems = items.filter(PendingMemoryItem::canApprove)
                    val approvableIds = approvableItems.map(PendingMemoryItem::id)
                    val mixedApprovableIds = approvableItems.filter(PendingMemoryItem::isMixedBatch).map(PendingMemoryItem::id)
                    val allIds = items.map(PendingMemoryItem::id)
                    val batchApproveBlocked = queueState.blockedIds(approvableIds).isNotEmpty()
                    val batchDiscardBlocked = queueState.blockedIds(allIds).isNotEmpty()
                    if (items.size > 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HermesButton(
                                text = "批准当前可批准项 (${approvableIds.size})",
                                style = HermesButtonStyle.Primary,
                                enabled = !busy && approvableIds.isNotEmpty() && !batchApproveBlocked,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (mixedApprovableIds.isNotEmpty()) {
                                        confirmBatchApproveIds = approvableIds to mixedApprovableIds
                                    } else {
                                        approveTargets("all", approvableIds)
                                    }
                                },
                            )
                            HermesButton(
                                text = "丢弃当前所列 (${items.size})",
                                style = HermesButtonStyle.Danger,
                                enabled = !busy && !batchDiscardBlocked,
                                modifier = Modifier.weight(1f),
                                onClick = { confirmBatchDiscardIds = allIds },
                            )
                        }
                    }

                    items.forEach { item ->
                        val itemBlocked = item.id in queueState.unverifiedOps
                        PendingMemoryItemCard(
                            item = item,
                            errorText = queueState.itemErrors[item.id],
                            enabled = !busy && !itemBlocked,
                            onApprove = {
                                if (item.isMixedBatch) {
                                    confirmMixedApprove = item
                                } else {
                                    approveTargets(item.id, scopedIds = null)
                                }
                            },
                            onDiscard = { discardTargets(item.id, scopedIds = null) },
                        )
                    }
                }
            }
        }
    }

    confirmMixedApprove?.let { targetItem ->
        val targetsLabel =
            targetItem.operations
                .map { formatMemoryTarget(it.target) }
                .distinct()
                .joinToString("、")
        SettingsConfirmDialog(
            title = "确认整批批准（${targetItem.id}）",
            impact =
                "此待审记录包含 ${targetItem.operations.size} 项修改（$targetsLabel）。" +
                    "服务端按记录 ID 整批生效，批准会同时写入上述全部修改，无法仅选其中一部分。" +
                    "若只想保留其中一项，请先丢弃本条记录，再回到记忆列表手动修改。",
            confirmLabel = "仍整批批准",
            destructive = true,
            confirmEnabled = !busy && targetItem.id !in queueState.unverifiedOps,
            onDismiss = { confirmMixedApprove = null },
            onConfirm = {
                confirmMixedApprove = null
                approveTargets(targetItem.id, scopedIds = null)
            },
        )
    }

    confirmBatchApproveIds?.let { (targetIds, mixedIds) ->
        SettingsConfirmDialog(
            title = "确认批量批准 ${targetIds.size} 项（含复合修改）",
            impact =
                "所列可批准记录中包含 ${mixedIds.size} 条复合修改（${mixedIds.joinToString("、")}）。" +
                    "服务端按记录 ID 整批生效，批准会同时应用这些记录里的全部修改。" +
                    "不会影响当前列表之外新产生的待审写入。",
            confirmLabel = "仍整批批准",
            destructive = true,
            confirmEnabled = !busy && queueState.blockedIds(targetIds).isEmpty(),
            onDismiss = { confirmBatchApproveIds = null },
            onConfirm = {
                confirmBatchApproveIds = null
                approveTargets("all", scopedIds = targetIds)
            },
        )
    }

    confirmBatchDiscardIds?.let { targetIds ->
        SettingsConfirmDialog(
            title = "确认丢弃当前所列 ${targetIds.size} 项",
            impact = "仅丢弃当前屏幕上显示的 ${targetIds.size} 条记录 ID，不会影响之后新产生的待审写入。",
            confirmLabel = "确认丢弃",
            destructive = true,
            confirmEnabled = !busy && queueState.blockedIds(targetIds).isEmpty(),
            onDismiss = { confirmBatchDiscardIds = null },
            onConfirm = {
                confirmBatchDiscardIds = null
                discardTargets("all", scopedIds = targetIds)
            },
        )
    }
}

@Composable
private fun PendingMemoryItemCard(
    item: PendingMemoryItem,
    errorText: String?,
    enabled: Boolean,
    onApprove: () -> Unit,
    onDiscard: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .padding(12.dp)
                .testTag("pending-memory-item-${item.id}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = item.id,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = scheme.primary,
            )
            HermesTonalBadge(
                text = formatMemoryOrigin(item.origin),
                tone = HermesBadgeTone.Neutral,
                tabular = false,
            )
            item.createdAtSeconds?.let { sec ->
                Text(
                    text = formatPendingMemoryTimestamp(sec),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        if (item.stale || item.unpinned || item.operations.isEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (item.stale) {
                    HermesTonalBadge(text = "已过期：原条目已变更", tone = HermesBadgeTone.Warning, tabular = false)
                }
                if (item.unpinned || item.operations.isEmpty()) {
                    HermesTonalBadge(text = "未固定或内容不可读：请丢弃后重试", tone = HermesBadgeTone.Danger, tabular = false)
                }
            }
        }
        if (item.isMixedBatch) {
            HermesStateBanner(
                title = "此待审 ID 包含 ${item.operations.size} 项修改。服务端按 ID 整批生效；若只需保留其中一项，请先丢弃后在记忆页面手动修改。",
                tone = HermesStateTone.Warn,
            )
        }
        if (item.summary.isNotBlank()) {
            Text(
                text = item.summary,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurface,
            )
        }
        item.operations.forEach { op ->
            PendingMemoryOperationBlock(op)
        }
        if (!errorText.isNullOrBlank()) {
            HermesStateBanner(title = "失败：$errorText", tone = HermesStateTone.Error)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HermesButton(
                text = "丢弃",
                style = HermesButtonStyle.Tonal,
                enabled = enabled,
                modifier = Modifier.weight(1f),
                onClick = onDiscard,
            )
            HermesButton(
                text = if (item.isMixedBatch) "整批批准" else "批准",
                style = HermesButtonStyle.Primary,
                enabled = enabled && item.canApprove,
                modifier = Modifier.weight(1f),
                onClick = onApprove,
            )
        }
    }
}

@Composable
private fun PendingMemoryOperationBlock(op: PendingMemoryOperation) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(scheme.surfaceContainer, RoundedCornerShape(10.dp))
                .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            HermesTonalBadge(text = formatMemoryTarget(op.target), tone = HermesBadgeTone.Secondary, tabular = false)
            HermesTonalBadge(text = formatMemoryAction(op.action), tone = HermesBadgeTone.Neutral, tabular = false)
            if (op.stale) {
                HermesTonalBadge(text = "冲突/已过期", tone = HermesBadgeTone.Warning, tabular = false)
            }
        }
        val matchIdx =
            if (!op.before.isNullOrEmpty() && !op.oldText.isNullOrEmpty()) {
                op.before.indexOf(op.oldText)
            } else {
                -1
            }
        if (op.before != null) {
            val highlightedBefore =
                if (matchIdx >= 0 && op.oldText != null) {
                    buildAnnotatedString {
                        append(op.before)
                        addStyle(
                            SpanStyle(background = semantic.danger.copy(alpha = 0.2f)),
                            matchIdx,
                            matchIdx + op.oldText.length,
                        )
                    }
                } else {
                    buildAnnotatedString { append(op.before) }
                }
            Text(text = "变更前", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            Text(text = highlightedBefore, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
        }
        if (op.after != null) {
            val afterText = op.after
            val highlightedAfter =
                if (matchIdx >= 0 &&
                    op.newText != null &&
                    matchIdx + op.newText.length <= afterText.length &&
                    afterText.startsWith(op.newText, matchIdx)
                ) {
                    buildAnnotatedString {
                        append(afterText)
                        addStyle(
                            SpanStyle(background = semantic.success.copy(alpha = 0.2f)),
                            matchIdx,
                            matchIdx + op.newText.length,
                        )
                    }
                } else {
                    buildAnnotatedString { append(afterText) }
                }
            Text(text = "变更后", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            Text(text = highlightedAfter, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
        } else if (op.before == null && !op.newText.isNullOrBlank()) {
            Text(text = "拟写入", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            Text(text = op.newText, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
        }
    }
}

private fun formatMemoryTarget(raw: String): String =
    when (raw.lowercase(Locale.ROOT)) {
        "memory" -> "MEMORY.md"
        "user" -> "USER.md"
        else -> raw.ifBlank { "未知目标" }
    }

private fun formatMemoryAction(raw: String): String =
    when (raw.lowercase(Locale.ROOT)) {
        "add" -> "新增"
        "patch" -> "局部修改"
        "replace" -> "整条覆盖"
        "remove" -> "删除"
        "batch" -> "批量修改"
        else -> raw.ifBlank { "修改" }
    }

private fun formatMemoryOrigin(raw: String): String =
    when (raw.lowercase(Locale.ROOT)) {
        "background_review" -> "后台回顾"
        "foreground" -> "前台对话"
        else -> raw.ifBlank { "待审" }
    }

private val pendingMemoryTimestampFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun formatPendingMemoryTimestamp(seconds: Double): String {
    if (!seconds.isFinite() || seconds <= 0.0) return ""
    val millis = seconds * 1000.0
    if (!millis.isFinite() || millis > Long.MAX_VALUE.toDouble()) return ""
    return pendingMemoryTimestampFormatter
        .withLocale(Locale.getDefault())
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(millis.toLong()))
}
