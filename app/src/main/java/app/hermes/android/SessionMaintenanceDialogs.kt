package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal const val MAX_BULK_DELETE_BATCH: Int = 100
private val unixHostPathRegex =
    Regex("""(?<![A-Za-z0-9:/])/(?:Users|home|root|var|etc|tmp|opt|srv|private|Volumes|mnt|media|proc|sys|workspace)(?:/[^\s"'<>|]+)+""")
private val windowsHostPathRegex =
    Regex("""(?:[A-Za-z]:\\|\\\\[A-Za-z0-9_.-]+\\)[^\s"'<>|]+""")
private val hostKeyValueRegex =
    Regex("""(?i)\b(?:cwd|host|workspace_path|stored_path)\s*[:=]\s*[^\s,;]+""")

internal fun sanitizeMaintenanceDisplayText(raw: String): String {
    if (raw.isBlank()) return ""
    return raw
        .replace(hostKeyValueRegex, "")
        .replace(unixHostPathRegex, "[已隐藏路径]")
        .replace(windowsHostPathRegex, "[已隐藏路径]")
        .replace(Regex("""[ \t]{2,}"""), " ")
        .trim()
}

internal fun sanitizeForeignSessionItemForUi(item: ForeignSessionItem): ForeignSessionItem =
    item.copy(
        label = sanitizeMaintenanceDisplayText(item.label).ifBlank { foreignSourceLabel(item.source) },
        title = sanitizeMaintenanceDisplayText(item.title).ifBlank { "未命名外部对话" },
        excerpt = sanitizeMaintenanceDisplayText(item.excerpt),
    )

internal fun sanitizeForeignPreviewForUi(preview: ForeignSessionPreviewData): ForeignSessionPreviewData =
    preview.copy(
        messages =
            preview.messages.map { (role, text) ->
                role to sanitizeMaintenanceDisplayText(text)
            },
    )

internal fun foreignSourceLabel(source: String): String =
    when (source.trim().lowercase()) {
        "claude" -> "Claude Code"
        "codex" -> "Codex"
        else -> "外部对话"
    }

internal fun shouldApplyForeignPreviewResult(
    currentPreviewId: String?,
    requestItemId: String,
    currentSeq: Int,
    requestSeq: Int,
): Boolean = currentPreviewId == requestItemId && currentSeq == requestSeq

@Immutable
internal data class BulkDeleteItemEligibility(
    val selectable: Boolean,
    val defaultSelectOnSelectAll: Boolean,
    val isPinned: Boolean,
    val shortBlockedHint: String?,
)

internal fun assessBulkDeleteEligibility(
    item: SessionSidebarItem,
    localShelf: SessionShelf?,
): BulkDeleteItemEligibility {
    if (item.hasPendingApproval || item.status == "待批准") {
        return BulkDeleteItemEligibility(
            selectable = false,
            defaultSelectOnSelectAll = false,
            isPinned = item.cloudPinned || localShelf == SessionShelf.Pinned,
            shortBlockedHint = "待批准不可删",
        )
    }
    if (item.isExternalChannelItem()) {
        return BulkDeleteItemEligibility(
            selectable = false,
            defaultSelectOnSelectAll = false,
            isPinned = false,
            shortBlockedHint = "外部会话只读",
        )
    }
    if (item.hasUnknownSourceChannel()) {
        return BulkDeleteItemEligibility(
            selectable = false,
            defaultSelectOnSelectAll = false,
            isPinned = false,
            shortBlockedHint = "来源未核实",
        )
    }
    if (item.key.startsWith("group:")) {
        return BulkDeleteItemEligibility(
            selectable = false,
            defaultSelectOnSelectAll = false,
            isPinned = false,
            shortBlockedHint = "托管群不可删",
        )
    }
    if (item.key.startsWith("local:")) {
        return BulkDeleteItemEligibility(
            selectable = false,
            defaultSelectOnSelectAll = false,
            isPinned = false,
            shortBlockedHint = "草稿不可删",
        )
    }
    val assessment = assessSessionDelete(item, localShelf)
    if (!assessment.canDelete) {
        return BulkDeleteItemEligibility(
            selectable = false,
            defaultSelectOnSelectAll = false,
            isPinned = assessment.isPinnedWarning,
            shortBlockedHint = if (assessment.isPinnedWarning) "请先取消置顶" else "运行中不可删",
        )
    }
    return BulkDeleteItemEligibility(
        selectable = true,
        defaultSelectOnSelectAll = !assessment.isPinnedWarning,
        isPinned = assessment.isPinnedWarning,
        shortBlockedHint = null,
    )
}

internal fun selectAllBulkDeleteKeys(
    items: List<SessionSidebarItem>,
    localShelves: List<ShelvedSession> = emptyList(),
    maxCount: Int = MAX_BULK_DELETE_BATCH,
): Set<String> {
    val result = LinkedHashSet<String>()
    for (item in items) {
        if (result.size >= maxCount) break
        val shelf = localShelves.firstOrNull { it.matches(item) }?.shelf
        val eligibility = assessBulkDeleteEligibility(item, shelf)
        if (eligibility.selectable && eligibility.defaultSelectOnSelectAll) {
            result.add(item.key)
        }
    }
    return result
}

@Composable
internal fun SessionBulkDeleteConfirmDialog(
    selectedItems: List<SessionSidebarItem>,
    busy: Boolean = false,
    errorText: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val draftCount = remember(selectedItems) { selectedItems.count { it.hasLocalDraft } }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                text = "删除选中的 ${selectedItems.size} 条会话？",
                style = MaterialTheme.typography.titleMedium.tabular(),
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text =
                        buildString {
                            append("将从服务器永久删除所选会话及其对话记录（可能连带清除已压缩历史链），且无法一键恢复。")
                            if (draftCount > 0) {
                                append("\n其中 $draftCount 条有本机草稿。只清理已确认删除的会话。")
                            }
                        },
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                if (!errorText.isNullOrBlank()) {
                    SettingsNoticeCard(text = errorText, tone = HermesBadgeTone.Danger)
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    onClick = onDismiss,
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (busy) "删除中…" else "确认删除",
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onConfirm()
                    },
                    style = HermesButtonStyle.Danger,
                    enabled = !busy && selectedItems.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}

@Immutable
internal data class EmptySessionTarget(
    val profile: String,
    val owner: String,
    val authGen: Int,
    val grant: Long = 0L,
    val epoch: Long = 0L,
)

internal sealed interface EmptyCleanupStep {
    data object Waiting : EmptyCleanupStep
    data object Counting : EmptyCleanupStep
    data class Reviewed(val count: Int) : EmptyCleanupStep
    data object Deleting : EmptyCleanupStep
    data object Complete : EmptyCleanupStep
    data class Failed(val message: String, val canCount: Boolean = true) : EmptyCleanupStep
}

/** A review is consumed on the first tap. A failed or interrupted delete never reinstates it. */
internal class EmptySessionsCleanup(private val target: EmptySessionTarget) {
    var step by mutableStateOf<EmptyCleanupStep>(EmptyCleanupStep.Waiting)
        private set

    private suspend fun request(run: suspend () -> Result<Int>): Result<Int> {
        val result: Result<Int> = try {
            run()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.failure(cancelled)
        } catch (error: Exception) {
            Result.failure(error)
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    private fun failure(result: Result<Int>, fallback: String): EmptyCleanupStep.Failed {
        val error = result.exceptionOrNull() as? ApiException
        return when (error?.httpCode) {
            401 -> EmptyCleanupStep.Failed("请重新登录", canCount = false)
            403 -> EmptyCleanupStep.Failed("没有清理权限", canCount = false)
            404, 405, 501 -> EmptyCleanupStep.Failed("当前服务器不支持清理空会话", canCount = false)
            else -> EmptyCleanupStep.Failed(fallback)
        }
    }

    suspend fun count(load: suspend (EmptySessionTarget) -> Result<Int>) {
        if (step != EmptyCleanupStep.Waiting && (step as? EmptyCleanupStep.Failed)?.canCount != true) return
        step = EmptyCleanupStep.Counting
        val result = request { load(target) }
        val count = result.getOrNull()
        step = if (count != null && count >= 0) EmptyCleanupStep.Reviewed(count)
        else failure(result, "暂时无法统计空会话")
    }

    suspend fun confirm(remove: suspend (EmptySessionTarget, Int) -> Result<Int>): Boolean {
        val reviewed = (step as? EmptyCleanupStep.Reviewed)?.count?.takeIf { it > 0 } ?: return false
        step = EmptyCleanupStep.Deleting
        val result = request { remove(target, reviewed) }
        if (result.getOrNull() == reviewed) {
            step = EmptyCleanupStep.Complete
            return true
        }
        val rejected = (result.exceptionOrNull() as? ApiException)?.maybeAccepted == false
        step = failure(result, if (rejected) "未能清理，请重新统计" else "清理结果未确认")
        return false
    }
}

@Composable
internal fun EmptySessionsCleanupDialog(
    target: EmptySessionTarget,
    onCountEmpty: suspend (EmptySessionTarget) -> Result<Int>,
    onDeleteEmpty: suspend (EmptySessionTarget, Int) -> Result<Int>,
    onDismiss: () -> Unit,
) {
    key(target) {
        val scope = rememberCoroutineScope()
        val haptics = LocalHapticFeedback.current
        val cleanup = remember { EmptySessionsCleanup(target) }
        val count by rememberUpdatedState(onCountEmpty)
        val remove by rememberUpdatedState(onDeleteEmpty)
        val dismiss by rememberUpdatedState(onDismiss)
        LaunchedEffect(cleanup) { cleanup.count(count) }

        val step = cleanup.step
        val deleting = step == EmptyCleanupStep.Deleting
        val reviewed = (step as? EmptyCleanupStep.Reviewed)?.count
        AlertDialog(
            onDismissRequest = { if (!deleting) dismiss() },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = {
                Text("清理空会话 · ${target.profile}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            },
            text = {
                when (step) {
                    EmptyCleanupStep.Waiting, EmptyCleanupStep.Counting -> ResponseWaitingDots(LocalPalette.current, "统计空会话")
                    EmptyCleanupStep.Deleting, EmptyCleanupStep.Complete -> ResponseWaitingDots(LocalPalette.current, "清理空会话")
                    is EmptyCleanupStep.Failed -> Text(step.message)
                    is EmptyCleanupStep.Reviewed -> Text(
                        if (step.count == 0) "没有可清理的空会话"
                        else "将永久删除 ${step.count} 条空会话。运行中和已归档的会话会保留。",
                        style = MaterialTheme.typography.bodyMedium.tabular(),
                    )
                }
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = if (reviewed == 0 || step is EmptyCleanupStep.Failed && !step.canCount) "知道了" else "取消",
                        onClick = { dismiss() },
                        style = HermesButtonStyle.Tonal,
                        enabled = !deleting,
                        modifier = Modifier.weight(1f),
                    )
                    if ((reviewed ?: 0) > 0) {
                        HermesButton(
                            text = "确认清理",
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                scope.launch { if (cleanup.confirm(remove)) dismiss() }
                            },
                            style = HermesButtonStyle.Danger,
                            modifier = Modifier.weight(1f),
                        )
                    } else if (step is EmptyCleanupStep.Failed && step.canCount) {
                        HermesButton(
                            text = "重新统计",
                            onClick = { scope.launch { cleanup.count(count) } },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ForeignSessionImportInlinePanel(
    items: List<ForeignSessionItem>,
    loading: Boolean,
    error: String?,
    onLoad: ((source: String?) -> Unit)?,
    onPreview: (suspend (String) -> Result<ForeignSessionPreviewData>)?,
    onImport: (suspend (String) -> Result<String>)?,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var selectedSource by remember { mutableStateOf<String?>(null) }
    var previewItem by remember { mutableStateOf<ForeignSessionItem?>(null) }
    var previewRequestSeq by remember { mutableIntStateOf(0) }
    var previewData by remember { mutableStateOf<ForeignSessionPreviewData?>(null) }
    var previewLoading by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var importingId by remember { mutableStateOf<String?>(null) }
    var importedIds by remember { mutableStateOf(emptySet<String>()) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    fun dismissPreview() {
        previewRequestSeq++
        previewItem = null
        previewData = null
        previewLoading = false
        previewError = null
    }

    val sanitizedItems =
        remember(items, selectedSource) {
            items
                .map(::sanitizeForeignSessionItemForUi)
                .filter { selectedSource == null || it.source.equals(selectedSource, ignoreCase = true) }
        }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesFilterChip(
                    label = "全部",
                    selected = selectedSource == null,
                    onClick = {
                        selectedSource = null
                        onLoad?.invoke(null)
                    },
                )
                HermesFilterChip(
                    label = "Claude Code",
                    selected = selectedSource == "claude",
                    onClick = {
                        selectedSource = "claude"
                        onLoad?.invoke("claude")
                    },
                )
                HermesFilterChip(
                    label = "Codex",
                    selected = selectedSource == "codex",
                    onClick = {
                        selectedSource = "codex"
                        onLoad?.invoke("codex")
                    },
                )
            }
            if (onLoad != null) {
                HermesIconButton(
                    icon = AppIconName.Refresh,
                    contentDescription = "刷新外部对话列表",
                    enabled = !loading,
                    onClick = { onLoad(selectedSource) },
                )
            }
        }

        Text(
            text = "仅导入脱敏后的对话文本，不展示也不上传宿主机路径。",
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = scheme.onSurfaceVariant,
        )

        if (!statusNotice.isNullOrBlank()) {
            SettingsNoticeCard(text = statusNotice.orEmpty(), tone = HermesBadgeTone.Success)
        }
        if (!error.isNullOrBlank()) {
            SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
        }

        when {
            loading && sanitizedItems.isEmpty() -> {
                ResponseWaitingDots(LocalPalette.current, "查找对话")
            }
            sanitizedItems.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EmptyStateArt(size = 88.dp)
                    Text(
                        text = "暂无可导入的 Claude Code / Codex 对话",
                        fontSize = 12.sp,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    sanitizedItems.take(20).forEach { item ->
                        val isImported = item.alreadyImported || item.id in importedIds
                        val timeText = formatMaintenanceEpochSec(item.mtimeEpochSec)
                        val meta =
                            listOfNotNull(
                                foreignSourceLabel(item.source),
                                "${item.turnCount} 轮",
                                timeText.takeIf(String::isNotBlank),
                            ).joinToString(" · ")
                        HermesListRow(
                            title = item.title,
                            subtitle = if (item.excerpt.isNotBlank()) "$meta\n${item.excerpt}" else meta,
                            icon = AppIconName.Doc,
                            trailingContent = {
                                if (isImported) {
                                    HermesTonalBadge(text = "已导入", tone = HermesBadgeTone.Success, tabular = false)
                                } else {
                                    AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                                }
                            },
                            onClick = {
                                val reqSeq = ++previewRequestSeq
                                previewItem = item
                                previewData = null
                                previewError = null
                                if (onPreview != null) {
                                    previewLoading = true
                                    scope.launch {
                                        val res = onPreview(item.id)
                                        if (!shouldApplyForeignPreviewResult(previewItem?.id, item.id, previewRequestSeq, reqSeq)) {
                                            return@launch
                                        }
                                        previewLoading = false
                                        res
                                            .onSuccess { raw -> previewData = sanitizeForeignPreviewForUi(raw) }
                                            .onFailure { err ->
                                                previewError = "暂时无法打开预览"
                                            }
                                    }
                                } else {
                                    previewLoading = false
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    val activeItem = previewItem
    if (activeItem != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val alreadyImported = activeItem.alreadyImported || previewData?.alreadyImported == true || activeItem.id in importedIds
        val busy = importingId == activeItem.id
        ModalBottomSheet(
            onDismissRequest = { if (!busy) dismissPreview() },
            sheetState = sheetState,
            containerColor = scheme.surfaceContainer,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            dragHandle = { HermesBottomSheetHandle() },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = activeItem.title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${foreignSourceLabel(activeItem.source)} · ${activeItem.turnCount} 轮",
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = scheme.onSurfaceVariant,
                )
                if (!previewError.isNullOrBlank()) {
                    SettingsNoticeCard(text = previewError.orEmpty(), tone = HermesBadgeTone.Danger)
                }
                when {
                    previewLoading -> {
                        ResponseWaitingDots(LocalPalette.current, "读取预览")
                    }
                    previewData != null -> {
                        val messages = previewData!!.messages
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(messages) { (role, text) ->
                                Column(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(scheme.surfaceContainerLow, RoundedCornerShape(12.dp))
                                            .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = if (role.equals("user", ignoreCase = true)) "你" else "助手",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = scheme.primary,
                                    )
                                    Text(
                                        text = text,
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        color = scheme.onSurface,
                                        maxLines = 5,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    activeItem.excerpt.isNotBlank() -> {
                        Text(
                            text = activeItem.excerpt,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        onClick = { dismissPreview() },
                        style = HermesButtonStyle.Tonal,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text =
                            when {
                                alreadyImported -> "已导入"
                                busy -> "导入中…"
                                else -> "确认导入"
                            },
                        onClick = {
                            val importer = onImport ?: return@HermesButton
                            importingId = activeItem.id
                            previewError = null
                            scope.launch {
                                val res = importer(activeItem.id)
                                importingId = null
                                res
                                    .onSuccess {
                                        importedIds = importedIds + activeItem.id
                                        statusNotice = "已导入「${activeItem.title}」"
                                        dismissPreview()
                                    }.onFailure { err ->
                                        previewError = "请先查看会话列表，确认是否已导入"
                                    }
                            }
                        },
                        style = HermesButtonStyle.Primary,
                        enabled = !alreadyImported && !busy && onImport != null,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun formatMaintenanceEpochSec(epochSec: Long): String {
    if (epochSec <= 0L) return ""
    return runCatching {
        DateTimeFormatter
            .ofPattern("MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochSecond(epochSec))
    }.getOrDefault("")
}
