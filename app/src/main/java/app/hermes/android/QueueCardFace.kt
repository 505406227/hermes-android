package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.launch

@Composable
internal fun QueueCardFace(
    p: Palette,
    entry: QueuedPrompt,
    number: Int,
    height: Dp,
    modifier: Modifier = Modifier,
    stacked: Int = 0,
    paused: Boolean = false,
    onClick: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    alternatives: List<CustomAccessibilityAction> = emptyList(),
    dragHint: String? = null,
    flat: Boolean = false,
    lostCaption: String? = null,
    onDiscardLost: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val bounceSpec = HermesMotionTokens.spatialFastSpec<Float>()
    val reducedMotion = rememberReducedMotion()
    val scale by animateFloatAsState(
        if (pressed) 0.975f else 1f,
        bounceSpec,
        label = "队列卡按压",
    )
    val useFlat = flat && dragHint == null
    val shape = RoundedCornerShape(if (useFlat) 12.dp else 16.dp)
    val isDark = scheme.surface.luminance() < 0.5f
    val frontBg = if (isDark) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest
    val cardBg =
        when {
            useFlat -> Color.Transparent
            dragHint == null -> frontBg
            else -> p.raised
        }
    val edge = if (dragHint == null) p.line.copy(alpha = 0.55f) else p.accent
    val edgeWidth = if (dragHint == null) 0.5.dp else 1.5.dp
    val release = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()

    fun bounce(action: () -> Unit) {
        if (!reducedMotion) {
            scope.launch {
                release.snapTo(0.975f)
                release.animateTo(1f, bounceSpec)
            }
        }
        action()
    }

    var hit: Modifier = Modifier
    if (onClick != null) {
        hit =
            hit
                .testTag("queue-card-${entry.id}")
                .clickable(
                    interactionSource = interaction,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClickLabel = if (stacked > 0) "展开队列" else "查看全文",
                    onClick = { bounce(onClick) },
                ).semantics { customActions = alternatives }
    }

    Row(
        modifier
            .fillMaxWidth()
            .height(height)
            .padding(vertical = if (useFlat) 0.dp else 2.dp)
            .graphicsLayer {
                scaleX = scale * release.value
                scaleY = scale * release.value
            }.clip(shape)
            .background(cardBg, shape)
            .then(if (useFlat) Modifier else Modifier.border(edgeWidth, edge, shape))
            .then(hit),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val numberBase =
            if (onResume == null) {
                Modifier.width(if (useFlat) 40.dp else 48.dp)
            } else {
                Modifier.widthIn(min = 68.dp).padding(horizontal = 6.dp)
            }
        var numberHit = numberBase.fillMaxHeight()
        if (onClick != null) numberHit = numberHit.testTag("queue-number-${entry.id}")
        if (onResume != null) {
            numberHit =
                numberHit
                    .clickable(role = Role.Button, onClickLabel = "继续队列") { bounce(onResume) }
                    .semantics { contentDescription = "$number，继续队列" }
        }
        Box(numberHit, contentAlignment = Alignment.Center) {
            if (onResume != null) {
                Text(
                    "继续",
                    modifier =
                        Modifier
                            .background(scheme.primaryContainer, CircleShape)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    color = scheme.onPrimaryContainer,
                    style = typography.labelMedium,
                    maxLines = 1,
                )
            } else {
                Box(
                    Modifier.size(if (useFlat) 22.dp else 26.dp).clip(CircleShape).background(scheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(number.toString(), color = scheme.onSurfaceVariant, style = typography.labelSmall.tabular())
                }
            }
        }
        if (paused) {
            Text(
                "已暂停",
                modifier = Modifier.padding(end = 6.dp),
                style = typography.labelMedium,
                color = scheme.primary,
                maxLines = 1,
            )
        }
        val primaryText =
            dragHint ?: when {
                lostCaption != null ->
                    entry.text.ifBlank {
                        entry.attachments
                            .firstOrNull()
                            ?.name
                            .orEmpty()
                    }
                entry.uncertain && entry.draftOnly -> "追问未确认 · ${entry.text}"
                entry.uncertain -> "插话未确认 · ${entry.text}"
                entry.draftOnly -> "独立草稿 · ${entry.text.ifBlank {
                    entry.attachments
                        .firstOrNull()
                        ?.name
                        .orEmpty()
                }}"
                else ->
                    entry.text.ifBlank {
                        entry.attachments
                            .firstOrNull()
                            ?.name
                            .orEmpty()
                    }
            }
        val endPad =
            if (stacked > 0 || entry.reply != null || entry.references != null || onDiscardLost != null) 6.dp else 12.dp
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .padding(end = endPad),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            FadingQueueText(
                text = primaryText,
                ink = if (dragHint == null) scheme.onSurface else scheme.primary,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!lostCaption.isNullOrBlank() && dragHint == null) {
                Text(
                    text = lostCaption,
                    style = typography.labelSmall,
                    color = semantic.warning,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onDiscardLost != null && dragHint == null) {
            val pillShape = RoundedCornerShape(10.dp)
            Box(
                modifier =
                    Modifier
                        .heightIn(min = 38.dp)
                        .padding(end = 8.dp)
                        .clip(pillShape)
                        .clickable(role = Role.Button, onClickLabel = "丢弃丢失轮次", onClick = onDiscardLost)
                        .testTag("queue-discard-lost-${entry.id}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "丢弃",
                    modifier =
                        Modifier
                            .clip(pillShape)
                            .background(semantic.dangerContainer, pillShape)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = semantic.onDangerContainer,
                    maxLines = 1,
                )
            }
        }
        if (entry.reply != null) {
            HermesTonalBadge(
                text = "原文引用",
                modifier = Modifier.padding(end = 6.dp),
                tone = HermesBadgeTone.Secondary,
                tabular = false,
            )
        }
        if (entry.references != null) {
            HermesTonalBadge(
                text = if (entry.references.valid) "引用 ${entry.references.items.size}" else "引用未确认",
                modifier = Modifier.padding(end = 6.dp),
                tone = if (entry.references.valid) HermesBadgeTone.Neutral else HermesBadgeTone.Warning,
            )
        }
        if (entry.attachments.isNotEmpty()) {
            HermesTonalBadge(
                text = "${entry.attachments.size} 个附件",
                modifier = Modifier.padding(end = if (stacked > 0) 6.dp else 12.dp),
                tone = HermesBadgeTone.Neutral,
            )
        }
        if (stacked > 0) {
            HermesTonalBadge(
                text = "+$stacked",
                modifier = Modifier.padding(end = 12.dp),
                tone = HermesBadgeTone.Secondary,
            )
        }
    }
}

@Composable
private fun FadingQueueText(
    text: String,
    ink: Color,
    modifier: Modifier,
) {
    Text(
        text = remember(text) { text.replace('\r', ' ').replace('\n', ' ') },
        modifier = modifier,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        color = ink,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun QueueCardDetail(
    entry: QueuedPrompt,
    number: Int,
    onEdit: (String, String) -> Unit,
    onRemove: (String) -> Unit,
    close: () -> Unit,
    onReviewed: (String) -> Unit,
    onReturnDraft: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stackVertically = LocalDensity.current.fontScale >= 1.5f
    var editing by remember(entry.id) { mutableStateOf(false) }
    var draft by remember(entry.id) { mutableStateOf(entry.text) }
    val primaryLabel =
        when {
            entry.draftOnly && !entry.uncertain -> "放回输入框"
            entry.uncertain && entry.draftOnly -> "保留原稿"
            entry.uncertain -> "留在待发列表"
            editing -> "保存"
            else -> "编辑"
        }
    val primaryEnabled =
        (entry.draftOnly && !entry.uncertain) || !editing || draft.isNotBlank() || entry.attachments.isNotEmpty()
    val onPrimary: () -> Unit = {
        if (entry.draftOnly && !entry.uncertain) {
            onReturnDraft(entry.id)
            close()
        } else if (entry.uncertain) {
            onReviewed(entry.id)
            close()
        } else if (editing) {
            onEdit(entry.id, draft)
            close()
        } else {
            editing = true
        }
    }
    AlertDialog(
        modifier = Modifier.testTag("queue-detail"),
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            val title =
                when {
                    entry.uncertain && entry.draftOnly -> "这条追问送达了吗？"
                    entry.uncertain -> "这条插话送达了吗？"
                    entry.draftOnly -> "独立草稿"
                    else -> "队列消息 $number"
                }
            Text(title, style = typography.titleMediumEmphasized.tabular(), color = scheme.onSurface)
        },
        onDismissRequest = close,
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (entry.uncertain) {
                    Text("未收到回执，请先查看原会话。再次发送可能让同一操作执行两次。", color = scheme.error, style = typography.bodySmall)
                    HermesButton(
                        text = "已送达，移除本机副本",
                        style = HermesButtonStyle.Tonal,
                        destructive = true,
                        onClick = {
                            onRemove(entry.id)
                            close()
                        },
                        maxLines = Int.MAX_VALUE,
                    )
                }
                if (entry.draftOnly && !entry.uncertain) {
                    Text("这份草稿尚未发送。请先处理当前输入，再放回空输入框。", style = typography.bodySmall, color = scheme.onSurfaceVariant)
                    entry.firstTurn?.let { Text("新会话将恢复首轮选择 · ${it.model}", style = typography.bodySmall) }
                }
                if (editing) {
                    OutlinedTextField(
                        draft,
                        onValueChange = { draft = it },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().testTag("queue-edit"),
                        minLines = 2,
                        maxLines = 8,
                    )
                } else if (entry.text.isNotBlank()) {
                    Text(entry.text, style = typography.bodyMedium, color = scheme.onSurface)
                }
                entry.reply?.let { Text("原文 · ${it.excerpt}", style = typography.bodySmall, color = scheme.onSurfaceVariant) }
                entry.references?.let { refs ->
                    if (refs.valid) {
                        refs.items.forEach { Text("引用 · ${it.title}", style = typography.bodySmall, color = scheme.onSurfaceVariant) }
                    } else {
                        Text("引用已损坏，请拖回输入框处理", style = typography.bodySmall, color = scheme.error)
                    }
                }
                entry.attachments.forEach { attachment ->
                    Text(
                        attachment.name,
                        color = scheme.onSurfaceVariant,
                        style = typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            if (stackVertically) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HermesButton(
                        text = primaryLabel,
                        style = HermesButtonStyle.Primary,
                        enabled = primaryEnabled,
                        onClick = onPrimary,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                    )
                    if (!editing && !entry.uncertain) {
                        HermesButton(
                            text = "移除",
                            style = HermesButtonStyle.Danger,
                            onClick = {
                                onRemove(entry.id)
                                close()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                        )
                    }
                    HermesButton(
                        text = if (editing) "取消" else "关闭",
                        style = HermesButtonStyle.Tonal,
                        onClick = close,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!editing && !entry.uncertain) {
                        HermesButton(
                            text = "移除",
                            style = HermesButtonStyle.Danger,
                            onClick = {
                                onRemove(entry.id)
                                close()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        HermesButton(
                            text = if (editing) "取消" else "关闭",
                            style = HermesButtonStyle.Tonal,
                            onClick = close,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    HermesButton(
                        text = primaryLabel,
                        style = HermesButtonStyle.Primary,
                        enabled = primaryEnabled,
                        onClick = onPrimary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
    )
}
