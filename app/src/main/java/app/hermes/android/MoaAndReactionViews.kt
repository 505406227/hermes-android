package app.hermes.android

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.tabular

/**
 * Fixed 6-emoji reaction whitelist per design_system.md §6 & §7.2.
 * Emoji are strictly reserved for message reactions and NEVER used as UI icons.
 */
internal val MESSAGE_REACTION_EMOJIS: List<String> = listOf("👍", "❤️", "🎉", "🤔", "👀", "👎")

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReactionPicker(
    selected: String?,
    react: (String) -> Unit,
    dismiss: () -> Unit,
) {
    AlertDialog(
        title = { Text(if (selected == null) "添加回应" else "更换回应") },
        onDismissRequest = dismiss,
        text = {
            FlowRow(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (emoji in MESSAGE_REACTION_EMOJIS) {
                    val picked = emoji == selected
                    val label = if (picked) "当前回应 $emoji" else "回应 $emoji"
                    val colors = MaterialTheme.colorScheme
                    Box(
                        Modifier
                            .clip(MaterialTheme.shapes.medium)
                            .background(if (picked) colors.primaryContainer else colors.surfaceContainerHigh)
                            .clickable(enabled = !picked, role = Role.Button) {
                                dismiss()
                                react(emoji)
                            }.semantics { contentDescription = label }
                            .heightIn(min = HandTarget)
                            .widthIn(min = HandTarget)
                            .padding(8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(emoji, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
        dismissButton = {
            if (selected != null) {
                TextButton(onClick = {
                    dismiss()
                    react(selected)
                }) { Text("取消我的回应 $selected") }
            }
        },
    )
}

@Immutable
internal data class ReactionChipGroup(
    val emoji: String,
    val count: Int,
    val reactedByUser: Boolean,
    val pending: Boolean = false,
)

@Immutable
internal data class OptimisticReactionToggle(
    val updatedItems: List<MessageReactionItem>,
    val wireEmoji: String?,
)

internal fun isValidReactionEmoji(emoji: String): Boolean {
    val trimmed = emoji.trim()
    if (trimmed.isEmpty()) return false
    val codePoints = trimmed.codePointCount(0, trimmed.length)
    return codePoints in 1..MAX_REACTION_EMOJI_CODE_POINTS
}

internal fun canReactToMessage(
    serverRowId: Long?,
    allowReactions: Boolean,
): Boolean = allowReactions && serverRowId != null && serverRowId > 0L

internal fun aggregateMessageReactions(
    items: List<MessageReactionItem>,
    pendingEmoji: String? = null,
): List<ReactionChipGroup> {
    if (items.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<MessageReactionItem>>()
    for (item in items) {
        val key = item.emoji.trim()
        if (key.isEmpty()) continue
        grouped.getOrPut(key) { mutableListOf() }.add(item)
    }
    return grouped.entries.map { (emoji, list) ->
        ReactionChipGroup(
            emoji = emoji,
            count = list.size,
            reactedByUser = list.any { it.author.equals("user", ignoreCase = true) },
            pending = pendingEmoji != null && pendingEmoji == emoji,
        )
    }
}

/**
 * Computes optimistic reaction state for `message.react` with `author = "user"`.
 * Clicking an emoji the user already added clears it (`wireEmoji = null`); otherwise sets it.
 */
internal fun toggleOptimisticUserReaction(
    current: List<MessageReactionItem>,
    emoji: String,
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
): OptimisticReactionToggle? {
    val clean = emoji.trim()
    if (!isValidReactionEmoji(clean)) return null
    val alreadyReacted =
        current.any { it.author.equals("user", ignoreCase = true) && it.emoji.trim() == clean }
    return if (alreadyReacted) {
        val next =
            current.filterNot {
                it.author.equals("user", ignoreCase = true) && it.emoji.trim() == clean
            }
        OptimisticReactionToggle(updatedItems = next, wireEmoji = null)
    } else {
        val withoutOldUser = current.filterNot { it.author.equals("user", ignoreCase = true) }
        val next = withoutOldUser + MessageReactionItem(emoji = clean, author = "user", atEpochSec = nowEpochSec)
        OptimisticReactionToggle(updatedItems = next, wireEmoji = clean)
    }
}

internal fun formatMoaProgressSummary(progress: MoaTurnProgress): String {
    if (!progress.active) return ""
    val aggName =
        progress.aggregator
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let(::shortModelDisplayName)
    return when {
        progress.phase.equals("aggregator", ignoreCase = true) ||
            (progress.refsTotal > 0 && progress.refsDone >= progress.refsTotal) ->
            if (aggName != null) "正在合成最终回复 · $aggName" else "正在合成最终回复"
        progress.refsTotal > 0 ->
            "多模型参考中 (${progress.refsDone.coerceIn(0, progress.refsTotal)}/${progress.refsTotal})"
        else -> "多模型合成中"
    }
}

internal fun formatMoaLinkLabel(references: List<MoaReferenceOutput>): String = if (references.isEmpty()) "" else "${references.size} 模型合成"

@Composable
internal fun MoaProgressStrip(
    progress: MoaTurnProgress,
    modifier: Modifier = Modifier,
) {
    if (!progress.active) return
    val summary = formatMoaProgressSummary(progress)
    if (summary.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val reducedMotion = rememberReducedMotion()
    val dotAlpha =
        if (reducedMotion) {
            1f
        } else {
            val transition = rememberInfiniteTransition(label = "moaDotPulse")
            val animated by transition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
                label = "moaDotAlpha",
            )
            animated
        }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(scheme.surfaceContainerLow)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(7.dp)
                    .graphicsLayer { alpha = dotAlpha }
                    .clip(CircleShape)
                    .background(actionAccent, CircleShape),
        )
        AppIcon(name = AppIconName.Sparkle, size = 15.dp, tint = actionAccent)
        Text(
            text = summary,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium.tabular(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessageReactionBar(
    reactions: List<MessageReactionItem>,
    pendingEmoji: String? = null,
    enabled: Boolean = true,
    onToggleReaction: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val groups = remember(reactions, pendingEmoji) { aggregateMessageReactions(reactions, pendingEmoji) }
    if (groups.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val canTap = enabled && pendingEmoji == null

    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        groups.forEach { group ->
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed && canTap) 0.96f else 1f,
                animationSpec = if (reducedMotion) snap() else tween(120),
                label = "reactionPillScale",
            )
            val bgColor = if (group.reactedByUser) scheme.primaryContainer else scheme.surfaceContainerHigh
            val textColor = if (group.reactedByUser) scheme.onPrimaryContainer else scheme.onSurfaceVariant

            Row(
                modifier =
                    Modifier
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            alpha = if (group.pending) 0.6f else 1f
                        }.heightIn(min = HandTarget)
                        .widthIn(min = HandTarget)
                        .clip(CircleShape)
                        .background(bgColor, CircleShape)
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = canTap,
                            role = Role.Button,
                            onClickLabel = if (group.reactedByUser) "取消 ${group.emoji} 回应" else "贴上 ${group.emoji} 回应",
                        ) {
                            onToggleReaction(group.emoji)
                        }.semantics {
                            selected = group.reactedByUser
                            val who = when {
                                group.reactedByUser && group.count > 1 -> "我和 Agent"
                                group.reactedByUser -> "我"
                                else -> "Agent"
                            }
                            contentDescription = "$who 回应 ${group.emoji}，共 ${group.count} 个"
                        }.padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = group.emoji,
                    fontSize = 13.sp,
                    lineHeight = 16.sp,
                )
                if (group.count > 1) {
                    Text(
                        text = group.count.toString(),
                        color = textColor,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        fontWeight = if (group.reactedByUser) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

/**
 * MoA 多模型参考稿底部弹层（严格遵守 design_system.md §7.5：顶部仅小横条，无标题栏、无 ✕）。
 * 顶部横向筛选标签切换单窗展示各参考模型输出，不堆叠撑屏。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MoaReferencesBottomSheet(
    references: List<MoaReferenceOutput>,
    aggregator: String = "",
    onDismiss: () -> Unit,
) {
    if (references.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedIdx by remember(references) { mutableIntStateOf(0) }
    val safeIndex = selectedIdx.coerceIn(0, references.lastIndex)
    val activeRef = references[safeIndex]

    ModalBottomSheet(
        onDismissRequest = onDismiss,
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
                    .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                references.forEachIndexed { idx, ref ->
                    val label =
                        ref.label
                            .trim()
                            .takeIf { it.isNotEmpty() }
                            ?.let(::shortModelDisplayName)
                            ?: "模型 ${idx + 1}"
                    HermesFilterChip(
                        label = label,
                        selected = idx == safeIndex,
                        onClick = { selectedIdx = idx },
                    )
                }
            }

            if (aggregator.isNotBlank()) {
                Text(
                    text = "由 ${shortModelDisplayName(aggregator)} 综合以下参考稿生成",
                    color = scheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }

            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 380.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
            ) {
                Text(
                    text = sanitizeFreeTextHostPaths(activeRef.text).ifBlank { "（该参考模型无文本输出）" },
                    color = scheme.onSurface,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            }
        }
    }
}

@Composable
internal fun BackgroundTaskResultCard(
    p: Palette,
    item: BackgroundTaskItem,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape)
                .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.5f), shape),
    ) {
        Box(Modifier.width(3.dp).heightIn(min = 52.dp).background(LocalActionAccent.current))
        Column(
            modifier = Modifier.weight(1f).padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (item.pending) "后台任务执行中" else "后台任务结果",
                    color = scheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                HermesIconButton(
                    icon = AppIconName.Close,
                    contentDescription = "关闭后台结果",
                    compact = true,
                    onClick = onDismiss,
                )
            }
            Text(
                text = item.prompt,
                color = scheme.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            when {
                item.pending -> {
                    Text("不阻塞当前对话，完成后自动显示结果。", color = scheme.onSurfaceVariant, fontSize = 12.sp)
                }
                !item.error.isNullOrBlank() -> {
                    SettingsNoticeCard(text = sanitizeFreeTextHostPaths(item.error), tone = HermesBadgeTone.Danger)
                }
                !item.text.isNullOrBlank() -> {
                    AssistantMessageBody(p = p, source = sanitizeFreeTextHostPaths(item.text), allowTableExport = false)
                }
            }
        }
    }
}
