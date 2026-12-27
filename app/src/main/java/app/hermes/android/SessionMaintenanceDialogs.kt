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
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.tabular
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
    if (item.hasPendingApproval ||
        item.displayStatus == SessionDisplayStatus.NeedsConfirmation ||
        item.status == SessionDisplayStatus.NeedsConfirmation.label
    ) {
        return BulkDeleteItemEligibility(
            selectable = false,
            defaultSelectOnSelectAll = false,
            isPinned = item.cloudPinned || localShelf == SessionShelf.Pinned,
            shortBlockedHint = "待确认不可删",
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
    forkChildKeys: Set<String> = emptySet(),
): Set<String> {
    val allForkKeys = forkChildKeys + localShelves.mapNotNull { it.entry?.storedSessionId?.takeIf { _ -> it.isFork } }
    val result = LinkedHashSet<String>()
    for (item in items) {
        if (result.size >= maxCount) break
        val shelf = localShelves.firstOrNull { it.matches(item, allForkKeys) }?.shelf
        val eligibility = assessBulkDeleteEligibility(item, shelf)
        if (eligibility.selectable && eligibility.defaultSelectOnSelectAll) {
            result.add(item.key)
        }
    }
    return result
}

@Immutable
internal data class EmptySessionTarget(
    val profile: String,
    val owner: String,
    val authGen: Int,
    val grant: Long = 0L,
    val epoch: Long = 0L,
    val route: Long = 0L,
)

internal sealed interface EmptyCleanupStep {
    data object Waiting : EmptyCleanupStep

    data object Counting : EmptyCleanupStep

    data class Reviewed(
        val count: Int,
    ) : EmptyCleanupStep

    data object Deleting : EmptyCleanupStep

    data object Complete : EmptyCleanupStep

    data class Failed(
        val message: String,
        val canCount: Boolean = true,
    ) : EmptyCleanupStep
}

/** A review is consumed on the first tap. A failed or interrupted delete never reinstates it. */
internal class EmptySessionsCleanup(
    private val target: EmptySessionTarget,
) {
    var step by mutableStateOf<EmptyCleanupStep>(EmptyCleanupStep.Waiting)
        private set

    private suspend fun request(run: suspend () -> Result<Int>): Result<Int> {
        val result: Result<Int> =
            try {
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

    private fun failure(
        result: Result<Int>,
        fallback: String,
    ): EmptyCleanupStep.Failed {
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
        step =
            if (count != null && count >= 0) {
                EmptyCleanupStep.Reviewed(count)
            } else {
                failure(result, "暂时无法统计空会话")
            }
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
    botLabel: String? = null,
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
                Text(
                    "清理空会话" + (botLabel?.takeIf(String::isNotBlank)?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                when (step) {
                    EmptyCleanupStep.Waiting, EmptyCleanupStep.Counting ->
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(40.dp))
                    EmptyCleanupStep.Deleting, EmptyCleanupStep.Complete ->
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(40.dp))
                    is EmptyCleanupStep.Failed -> Text(step.message)
                    is EmptyCleanupStep.Reviewed ->
                        Text(
                            if (step.count == 0) {
                                "没有可清理的空会话"
                            } else {
                                "此 Bot 当前有 ${step.count} 条可清理的空会话。确认后将永久删除执行时符合条件的全部会话。" +
                                    "运行中、置顶、已归档和纯语音会话会保留。"
                            },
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
    reader: ForeignSessionReader,
    target: String,
    onOpen: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val page = reader.page
    val busy = reader.busy
    val selected = reader.selected
    LaunchedEffect(reader) { reader.load(null) }
    if (!reader.current) return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(target, style = MaterialTheme.typography.titleMedium)
        Text(
            "浏览运行 Hermes 的设备上的对话记录。点按一条对话可先预览。",
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(null, "claude", "codex").forEach { filter ->
                HermesFilterChip(
                    label = if (filter == null) "全部" else foreignSourceLabel(filter),
                    selected = reader.source == filter,
                    enabled = busy == null,
                    onClick = { scope.launch { reader.load(filter) } },
                )
            }
        }
        if (selected == null) {
            reader.error?.let {
                SettingsNoticeCard(it, tone = HermesBadgeTone.Danger)
                HermesButton(
                    text = "重新加载",
                    style = HermesButtonStyle.Tonal,
                    enabled = busy == null,
                    onClick = { scope.launch { reader.load(reader.source) } },
                )
            }
        }
        if (busy == ForeignSessionAction.ListPage) {
            HermesShimmerList(count = 3, lines = 2, modifier = Modifier.padding(vertical = 4.dp))
        }
        if (page != null) {
            if (page.unreadable > 0) {
                Text("本页有 ${page.unreadable} 条记录无法读取。", style = MaterialTheme.typography.bodySmall)
            }
            if (page.items.isEmpty() && busy == null && reader.error == null) {
                HermesEmptyStateArt(size = 88.dp)
                Text(if (page.nextOffset == null && reader.offset == 0) "暂无可导入的对话。" else "本页没有可导入的对话。")
            }
            page.items.forEach { row ->
                key(row.id) {
                    val item = remember(row) { sanitizeForeignSessionItemForUi(row) }
                    val meta =
                        listOf(
                            foreignSourceLabel(item.source),
                            "${item.turnCount} 条消息",
                            formatMaintenanceEpochSec(item.mtimeEpochSec),
                        ).filter(String::isNotBlank).joinToString(" · ")
                    HermesListRow(
                        title = item.title,
                        subtitle = if (item.excerpt.isBlank()) meta else "$meta\n${item.excerpt}",
                        icon = AppIconName.Doc,
                        trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant) },
                        onClick = { if (busy == null) scope.launch { reader.inspect(row) } },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                reader.previous.lastOrNull()?.let { previous ->
                    HermesButton(
                        text = "上一页",
                        style = HermesButtonStyle.Tonal,
                        enabled = busy == null,
                        onClick = { scope.launch { reader.load(reader.source, previous) } },
                    )
                }
                page.nextOffset?.let { next ->
                    HermesButton(
                        text = "下一页",
                        style = HermesButtonStyle.Tonal,
                        enabled = busy == null,
                        onClick = { scope.launch { reader.load(reader.source, next) } },
                    )
                }
            }
        }
    }
    if (selected == null) return
    val choice = remember(selected) { sanitizeForeignSessionItemForUi(selected) }
    val preview = remember(reader.preview) { reader.preview?.let(::sanitizeForeignPreviewForUi) }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = reader::dismissPreview,
        sheetState = sheet,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(choice.title, style = MaterialTheme.typography.titleLarge)
                Text(
                    "${foreignSourceLabel(choice.source)} · ${choice.turnCount} 条消息",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = scheme.onSurfaceVariant,
                )
            }
            item {
                if (preview?.existingSessionId != null) {
                    Text("已导入 $target。打开已有对话即可。")
                } else {
                    Text("将完整消息和工作目录信息保存在 $target。预览会隐藏部分路径，原文可能包含隐私信息。")
                    if (preview?.truncated == true) Text("仅预览末尾部分。导入包含前面的消息。")
                }
                reader.error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                if (busy == ForeignSessionAction.Preview) {
                    HermesShimmerList(count = 2, lines = 2, modifier = Modifier.padding(vertical = 4.dp))
                }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HermesButton(
                        text = "取消",
                        style = HermesButtonStyle.Tonal,
                        enabled = busy != ForeignSessionAction.Import,
                        onClick = reader::dismissPreview,
                    )
                    when {
                        busy == ForeignSessionAction.Import ->
                            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.45f).height(40.dp))
                        preview != null ->
                            HermesButton(
                                text = if (preview.existingSessionId != null) "打开已有对话" else "导入并打开",
                                style = HermesButtonStyle.Primary,
                                enabled = busy == null,
                                onClick = { scope.launch { reader.importOrOpen(onOpen) } },
                            )
                        busy == null ->
                            HermesButton(
                                text = "重新预览",
                                style = HermesButtonStyle.Tonal,
                                onClick = { scope.launch { reader.inspect(selected) } },
                            )
                    }
                }
            }
            items(preview?.messages.orEmpty()) { (role, text) ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .background(scheme.surfaceContainerLow)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(if (role == "user") "用户" else "助手", color = scheme.primary, style = MaterialTheme.typography.labelMedium)
                    Text(text, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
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
