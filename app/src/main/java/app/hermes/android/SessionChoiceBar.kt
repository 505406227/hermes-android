package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

internal enum class SessionMenu { Models, Reasoning, Usage }

internal data class SessionChoiceControls(
    val state: SessionParameterState,
    val menu: SessionMenu?,
    val catalog: ModelCatalogSnapshot?,
    val summary: SessionContextSummary?,
    val busy: Boolean,
    val open: (SessionMenu) -> Unit,
    val dismiss: () -> Unit,
    val selectModel: (String, String) -> Unit,
    val selectEffort: (String) -> Unit,
    val openDetails: () -> Unit,
    val compact: (() -> Unit)? = null,
    val toggleFast: (() -> Unit)? = null,
    val retry: (() -> Unit)? = null,
    val compacting: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val confirmation: SessionMutationOutcome.ConfirmationRequired? = null,
    val resetFirstTurn: (() -> Unit)? = null,
    val catalogWatch: ModelCatalogWatch? = null,
) {
    val enabled: Boolean get() = !state.applying && !busy && !compacting && confirmation == null
}

internal class AboveControlPosition(
    private val gap: Int,
    private val insetTop: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = anchorBounds.center.x - popupContentSize.width / 2
        val right = (windowSize.width - popupContentSize.width - gap).coerceAtLeast(gap)
        val y = anchorBounds.top - gap - popupContentSize.height
        return IntOffset(x.coerceIn(gap, right), y.coerceAtLeast(insetTop + gap))
    }
}

@Composable
private fun ChoiceAnchor(
    controls: SessionChoiceControls,
    target: SessionMenu,
    modifier: Modifier,
    button: @Composable () -> Unit,
    popup: @Composable (Dp) -> Unit,
) {
    val density = LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val status = WindowInsets.statusBars.getTop(density)
    var top by remember { mutableFloatStateOf(0f) }
    Box(
        modifier.onGloballyPositioned { top = it.boundsInWindow().top },
        contentAlignment = Alignment.CenterStart,
    ) {
        button()
        if (target != controls.menu || controls.confirmation != null || top <= 0f) return@Box
        val height = with(density) { (top - status - 2 * gap).coerceAtLeast(1f).toDp().coerceAtMost(464.dp) }
        val available = with(density) { (LocalWindowInfo.current.containerSize.width - 4 * gap).coerceAtLeast(1).toDp() }
        Popup(
            popupPositionProvider = remember(gap, status) { AboveControlPosition(gap, status) },
            onDismissRequest = { if (!controls.state.applying) controls.dismiss() },
            properties = PopupProperties(focusable = true),
        ) {
            Surface(
                modifier = Modifier.testTag("choice-popup").widthIn(max = available).heightIn(max = height),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(24.dp),
                shadowElevation = 6.dp,
            ) {
                popup(available)
            }
        }
    }
}

@Composable
internal fun SessionChoiceBar(
    controls: SessionChoiceControls,
    modifier: Modifier = Modifier,
) {
    val state = controls.state
    val scheme = MaterialTheme.colorScheme
    var target by remember { mutableStateOf<Pair<String, String>?>(null) }
    var requestedLevel by remember { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    LaunchedEffect(controls.menu, state, controls.error, controls.confirmation, target, requestedLevel) {
        when {
            controls.menu == null || !controls.error.isNullOrBlank() -> {
                applying = false
                target = null
                requestedLevel = null
            }
            state.applying -> applying = true
            shouldAutoDismissModelSheet(target, applying, state, controls.confirmation, controls.error) ||
                requestedLevel != null &&
                (state.reasoningEffort == requestedLevel || applying) -> controls.dismiss()
        }
    }

    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        ChoiceAnchor(
            controls,
            SessionMenu.Models,
            Modifier.weight(1f),
            button = {
                val title = shortModelDisplayName(state.model).ifBlank { "模型" }
                ChoiceButton(
                    tag = "session-model",
                    label = if (state.serviceTier == "fast") "$title · 极速" else title,
                    description = "选择模型，当前 ${state.model.ifBlank { "未知" }}",
                    enabled = !state.applying,
                    onClick = { controls.open(SessionMenu.Models) },
                )
            },
        ) { width ->
            ModelList(controls, width.coerceAtMost(348.dp)) { provider, model ->
                if (state.model == model && state.provider.equals(provider, true)) {
                    controls.dismiss()
                } else {
                    target = provider to model
                    applying = false
                    controls.selectModel(provider, model)
                }
            }
        }
        if (state.canSwitchReasoning && state.supportedReasoningEfforts.isNotEmpty()) {
            val level = state.reasoningEffort?.let(::reasoningEffortLabel) ?: "思考"
            ChoiceAnchor(
                controls,
                SessionMenu.Reasoning,
                Modifier.widthIn(max = 80.dp),
                button = {
                    ChoiceButton("session-reasoning", level, "思考等级，当前$level", !state.applying) {
                        controls.open(SessionMenu.Reasoning)
                    }
                },
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    ChoiceStatus(controls)
                    for (effort in state.supportedReasoningEfforts) {
                        OptionPill(
                            text = reasoningEffortLabel(effort),
                            checked = state.reasoningEffort == effort,
                            enabled = controls.enabled,
                            modifier = Modifier.testTag("effort-$effort").widthIn(min = 84.dp),
                        ) {
                            if (effort == state.reasoningEffort) {
                                controls.dismiss()
                            } else {
                                requestedLevel = effort
                                applying = false
                                controls.selectEffort(effort)
                            }
                        }
                    }
                }
            }
        }
        controls.summary?.let { summary ->
            ChoiceAnchor(
                controls,
                SessionMenu.Usage,
                Modifier.size(48.dp),
                button = {
                    UsageRing(summary) { controls.open(SessionMenu.Usage) }
                },
            ) { width -> UsagePopup(controls, summary, width.coerceAtMost(288.dp)) }
        }
    }
}

@Composable
private fun ChoiceButton(
    tag: String,
    label: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .testTag(tag)
            .semantics { contentDescription = description }
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelLarge,
            color = ink,
            maxLines = 1,
            overflow = if (tag == "session-model") TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
        )
        AppIcon(name = AppIconName.ChevronDown, size = 13.dp, tint = ink)
    }
}

private data class OptionRow(
    val provider: DesensitizedModelProvider,
    val model: String? = null,
) {
    val key: String get() = provider.slug.length.toString() + ":" + provider.slug + model.orEmpty()
}

@Composable
private fun ModelList(
    controls: SessionChoiceControls,
    width: Dp,
    onSelect: (String, String) -> Unit,
) {
    val state = controls.state
    WatchOpenModelCatalog(controls.catalogWatch, controls.retry)
    val rows =
        remember(controls.catalog) {
            buildList {
                for (provider in controls.catalog?.selectableProviders().orEmpty()) {
                    add(OptionRow(provider))
                    for (model in provider.models) add(OptionRow(provider, model))
                }
            }
        }
    val scheme = MaterialTheme.colorScheme
    val index = rows.indexOfFirst { it.model == state.model && it.provider.slug.equals(state.provider, true) }
    val initial = (index - 1).coerceAtLeast(0)
    val offset = if (rows.getOrNull(initial)?.model == null) 0.dp else 23.dp
    val offsetPx = with(LocalDensity.current) { offset.roundToPx() }
    val list = rememberLazyListState(initial, offsetPx)
    // Align the first non-empty list only. A live update must not steal the reader's position.
    LaunchedEffect(rows.isNotEmpty()) {
        if (rows.isNotEmpty() && initial > 0) list.scrollToItem(initial, offsetPx)
    }
    Column(Modifier.width(width).padding(horizontal = 12.dp, vertical = 10.dp)) {
        ChoiceStatus(controls)
        controls.resetFirstTurn?.let { reset ->
            TextButton(enabled = controls.enabled, onClick = reset, modifier = Modifier.testTag("first-model-reset")) {
                Text("恢复跟随 Bot")
            }
        }
        if (controls.toggleFast != null && state.canToggleFast) {
            HermesFilterChip(
                label = "极速",
                selected = state.serviceTier == "fast",
                enabled = controls.enabled,
                onClick = controls.toggleFast,
            )
        }
        if (rows.isEmpty()) {
            Text(
                if (controls.loading) "正在读取模型…" else "暂无可选模型",
                modifier = Modifier.padding(8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
            if (!controls.loading && controls.retry != null) TextButton(onClick = controls.retry) { Text("重新读取") }
        } else {
            LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(rows, key = { _, row -> row.key }) { i, entry ->
                    val provider = entry.provider
                    if (entry.model == null) {
                        Text(
                            provider.name.ifBlank { provider.slug },
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(start = 14.dp, top = if (i > 0) 9.dp else 2.dp, bottom = 2.dp),
                        )
                    } else {
                        OptionPill(
                            text = entry.model,
                            checked = index == i,
                            wide = true,
                            enabled = controls.enabled && state.canSwitchModel,
                            modifier = Modifier.fillMaxWidth().testTag("model-${provider.slug}/${entry.model}"),
                        ) { onSelect(provider.slug, entry.model) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChoiceStatus(controls: SessionChoiceControls) {
    val message =
        when {
            controls.error != null -> sanitizeModelConfirmationSummaryForDisplay(controls.error)
            controls.busy -> "当前回答完成后可切换"
            controls.compacting -> "正在压缩上下文"
            else -> controls.notice
        }
    if (!message.isNullOrBlank()) {
        val scheme = MaterialTheme.colorScheme
        Text(
            message,
            modifier = Modifier.widthIn(max = 268.dp).padding(8.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (controls.error == null) scheme.onSurfaceVariant else scheme.error,
        )
    }
}

@Composable
private fun OptionPill(
    text: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    wide: Boolean = false,
    select: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (checked) scheme.primaryContainer else scheme.surface)
            .semantics { selected = checked }
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = select)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = text,
            modifier = Modifier.weight(1f, fill = wide),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
            color =
                if (!enabled) {
                    scheme.onSurfaceVariant
                } else if (checked) {
                    scheme.onPrimaryContainer
                } else {
                    scheme.onSurface
                },
        )
        if (checked) Text("✓", color = scheme.primary, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun usageColor(summary: SessionContextSummary) =
    when {
        (summary.usageFraction ?: 0.0) >= 0.90 -> MaterialTheme.colorScheme.error
        (summary.usageFraction ?: 0.0) >= 0.75 -> LocalHermesSemanticColors.current.warning
        else -> MaterialTheme.colorScheme.primary
    }

@Composable
private fun UsageRing(
    summary: SessionContextSummary,
    open: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ink = usageColor(summary)
    val fraction = summary.usageFraction
    val label = summary.usagePercent?.let { "上下文已用${if (summary.estimated) "约" else ""}$it%" } ?: "上下文用量未知"
    Box(
        Modifier
            .size(48.dp)
            .testTag("session-context")
            .semantics { contentDescription = label }
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = open),
        contentAlignment = Alignment.Center,
    ) {
        if (fraction == null) {
            Text("—", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
        } else {
            Canvas(Modifier.size(18.dp)) {
                val stroke = Stroke(2.8.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(scheme.outlineVariant, style = stroke)
                if (fraction > 0) drawArc(ink, -90f, 360f * fraction.toFloat(), false, style = stroke)
            }
        }
    }
}

@Composable
private fun UsagePopup(
    controls: SessionChoiceControls,
    summary: SessionContextSummary,
    width: Dp,
) {
    val scheme = MaterialTheme.colorScheme
    val ink = usageColor(summary)
    Column(
        Modifier.width(width).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val percent = summary.usagePercent
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("上下文", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (percent != null) {
                Text(if (summary.estimated) "约 $percent%" else "$percent%", color = ink, style = MaterialTheme.typography.titleMedium)
            }
        }
        summary.usageFraction?.let { fraction ->
            LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth(), color = ink)
        }
        val numbers = MaterialTheme.typography.bodyMedium.tabular()
        if (summary.usageKnown) Text("已用 ${formatTokenCount(summary.usedTokens)}", style = numbers)
        if (summary.maxTokens > 0) Text("容量 ${formatTokenCount(summary.maxTokens)}", style = numbers)
        summary.remainingTokens?.let { Text("剩余 ${formatTokenCount(it)}", style = numbers) }
        if (percent == null) Text("暂时无法计算用量比例", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = {
                controls.dismiss()
                controls.openDetails()
            }) { Text("用量明细") }
            if (controls.compact != null) {
                TextButton(
                    enabled = controls.enabled,
                    onClick = {
                        controls.dismiss()
                        controls.compact()
                    },
                ) { Text(if (controls.compacting) "压缩中" else "压缩上下文") }
            }
        }
    }
}
