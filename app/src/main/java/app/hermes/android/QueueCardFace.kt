package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesMotionTokens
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
) {
    val scheme = MaterialTheme.colorScheme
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
    val shape = RoundedCornerShape(18.dp)
    val cardBg = if (dragHint == null) p.surface else p.raised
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
                    indication = null,
                    role = Role.Button,
                    onClickLabel = if (stacked > 0) "展开队列" else "查看全文",
                    onClick = { bounce(onClick) },
                ).semantics { customActions = alternatives }
    }

    Row(
        modifier
            .fillMaxWidth()
            .height(height)
            .padding(vertical = 2.dp)
            .graphicsLayer {
                scaleX = scale * release.value
                scaleY = scale * release.value
            }.clip(shape)
            .background(cardBg, shape)
            .border(edgeWidth, edge, shape)
            .then(hit),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        var numberHit = Modifier.width(if (onResume == null) 48.dp else 68.dp).fillMaxHeight()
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
                    Modifier.size(26.dp).clip(CircleShape).background(scheme.surfaceContainerHighest),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(number.toString(), color = scheme.onSurfaceVariant, style = typography.labelMedium.tabular())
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
        FadingQueueText(
            dragHint ?: when {
                entry.uncertain && entry.draftOnly -> "追问待核对 · ${entry.text}"
                entry.uncertain -> "插话待核对 · ${entry.text}"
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
            },
            if (dragHint == null) scheme.onSurface else scheme.primary,
            cardBg,
            Modifier.weight(1f).padding(end = if (stacked > 0) 6.dp else 14.dp),
        )
        if (entry.reply != null) Text("原文引用", style = MaterialTheme.typography.labelSmall)
        if (entry.references != null) {
            Text(
                text = if (entry.references.valid) "引用 ${entry.references.items.size}" else "引用待核实",
                style = MaterialTheme.typography.labelSmall,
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
    background: Color,
    modifier: Modifier,
) {
    var clipped by remember(text) { mutableStateOf(false) }
    Text(
        remember(text) { text.replace('\r', ' ').replace('\n', ' ') },
        modifier.drawWithCache {
            val width = 30.dp.toPx().coerceAtMost(size.width)
            val rtl = layoutDirection == LayoutDirection.Rtl
            val fade =
                Brush.horizontalGradient(
                    if (rtl) {
                        listOf(
                            background,
                            background.copy(alpha = 0f),
                        )
                    } else {
                        listOf(background.copy(alpha = 0f), background)
                    },
                    startX = if (rtl) 0f else size.width - width,
                    endX = if (rtl) width else size.width,
                )
            onDrawWithContent {
                drawContent()
                if (clipped) drawRect(fade)
            }
        },
        onTextLayout = { clipped = it.hasVisualOverflow },
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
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
    var editing by remember(entry.id) { mutableStateOf(false) }
    var draft by remember(entry.id) { mutableStateOf(entry.text) }
    AlertDialog(
        modifier = Modifier.testTag("queue-detail"),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            val title =
                when {
                    entry.uncertain && entry.draftOnly -> "这条追问送达了吗？"
                    entry.uncertain -> "这条插话送达了吗？"
                    entry.draftOnly -> "独立草稿"
                    else -> "队列消息 $number"
                }
            Text(title, style = typography.titleMediumEmphasized.tabular())
        },
        onDismissRequest = close,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (entry.uncertain) {
                    Text("未收到回执，请先核对原会话。再次发送可能让同一操作执行两次。", color = scheme.error)
                    TextButton(onClick = {
                        onRemove(entry.id)
                        close()
                    }) { Text("已送达，移除本机待发副本") }
                }
                if (entry.draftOnly && !entry.uncertain) {
                    Text("这份草稿尚未发送。请先处理当前输入，再放回空输入框核对。")
                    entry.firstTurn?.let { Text("新会话将恢复首轮选择 · ${it.model}") }
                }
                if (editing) {
                    OutlinedTextField(
                        draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth().testTag("queue-edit"),
                        minLines = 2,
                        maxLines = 8,
                    )
                } else if (entry.text.isNotBlank()) {
                    Text(entry.text, style = typography.bodyMedium)
                }
                entry.reply?.let { Text("原文 · ${it.excerpt}", style = typography.bodySmall) }
                entry.references?.let { refs ->
                    if (refs.valid) {
                        refs.items.forEach { Text("引用 · ${it.title}", style = MaterialTheme.typography.bodySmall) }
                    } else {
                        Text("引用已损坏，请拖回输入框处理")
                    }
                }
                entry.attachments.forEach { attachment ->
                    Text(
                        attachment.name,
                        Modifier.padding(top = 6.dp),
                        color = scheme.onSurfaceVariant,
                        style = typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            if (entry.draftOnly && !entry.uncertain) {
                TextButton(onClick = {
                    onReturnDraft(entry.id)
                    close()
                }) { Text("放回输入框") }
            } else {
                TextButton(enabled = !editing || draft.isNotBlank() || entry.attachments.isNotEmpty(), onClick = {
                    if (entry.uncertain) {
                        onReviewed(entry.id)
                        close()
                    } else if (editing) {
                        onEdit(entry.id, draft)
                        close()
                    } else {
                        editing = true
                    }
                }) {
                    Text(
                        when {
                            entry.uncertain && entry.draftOnly -> "已确认未送达，保留原稿"
                            entry.uncertain -> "已确认未送达，留在待发列表"
                            editing -> "保存"
                            else -> "编辑"
                        },
                    )
                }
            }
        },
        dismissButton = {
            Row {
                if (!editing && !entry.uncertain) {
                    TextButton(onClick = {
                        onRemove(entry.id)
                        close()
                    }) { Text("移除") }
                }
                TextButton(onClick = close) { Text(if (editing) "取消" else "关闭") }
            }
        },
    )
}
