package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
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
    val toggleFast: (() -> Unit)? = null,
    val retry: (() -> Unit)? = null,
    val compacting: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val pending: DeferredChoice? = null,
    val checkChoice: (() -> Unit)? = null,
    val confirmation: SessionMutationOutcome.ConfirmationRequired? = null,
    val resetFirstTurn: (() -> Unit)? = null,
    val catalogWatch: ModelCatalogWatch? = null,
    val firstTurn: Boolean = false,
    val recheck: (() -> Unit)? = null,
) {
    val enabled: Boolean get() = !state.applying && !busy && !compacting && confirmation == null

    fun canShow(target: SessionMenu): Boolean =
        when (target) {
            SessionMenu.Models -> state.canSwitchModel && state.modelIssue == null
            SessionMenu.Reasoning ->
                state.canSwitchReasoning &&
                    state.reasoningIssue == null &&
                    state.supportedReasoningEfforts.isNotEmpty()
            SessionMenu.Usage -> summary != null
        }

    fun accepts(menu: SessionMenu): Boolean =
        enabled && canShow(menu) && (pending == null || pending.review != ChoiceReview.Waiting || pending.menu == menu)
}

internal class AboveControlPosition(
    private val gap: Int,
    private val insetTop: Int,
    private val keyboardTop: Int = Int.MAX_VALUE,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = anchorBounds.center.x - popupContentSize.width / 2
        val right = (windowSize.width - popupContentSize.width - gap).coerceAtLeast(gap)
        val y = minOf(anchorBounds.top, keyboardTop, windowSize.height) - gap - popupContentSize.height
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
        if (target != controls.menu || !controls.canShow(target) || controls.confirmation != null || top <= 0f) return@Box
        // A focusable search popup can open the IME while the anchor itself stays put.
        val window = LocalWindowInfo.current.containerSize
        val keyboardTop = window.height - WindowInsets.ime.getBottom(density)
        val height = with(density) {
            (minOf(top.toInt(), keyboardTop) - status - 2 * gap).coerceAtLeast(1).toDp().coerceAtMost(464.dp)
        }
        val available = with(density) { (window.width - 4 * gap).coerceAtLeast(1).toDp() }
        Popup(
            popupPositionProvider = remember(gap, status, keyboardTop) { AboveControlPosition(gap, status, keyboardTop) },
            onDismissRequest = { if (!controls.state.applying) controls.dismiss() },
            properties = PopupProperties(focusable = true),
        ) {
            val frame = Modifier.testTag("choice-popup").widthIn(max = available).heightIn(max = height)
            if (target == SessionMenu.Reasoning) {
                Box(frame) { popup(available) }
            } else {
                Box(frame.glassSurface(MaterialTheme.shapes.large).clip(MaterialTheme.shapes.large)) { popup(available) }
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
    // A refused choice stays unavailable in this menu. Opening it again retries with fresh state.
    var unavailableModels by remember(controls.menu) { mutableStateOf(emptySet<Pair<String, String>>()) }
    var unavailableLevels by remember(controls.menu) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(controls.menu, state, controls.error, controls.confirmation, target, requestedLevel) {
        when {
            controls.menu != null && !controls.canShow(controls.menu) -> controls.dismiss()
            controls.menu == null || !controls.error.isNullOrBlank() -> {
                if (controls.menu != null) {
                    target?.let { unavailableModels = unavailableModels + it }
                    requestedLevel?.let { unavailableLevels = unavailableLevels + it }
                }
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

    Row(
        modifier.background(scheme.surfaceContainerLow.copy(.8f), CircleShape).padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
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
                    enabled = !state.applying && controls.canShow(SessionMenu.Models),
                    issue = state.modelIssue,
                    onClick = { controls.open(SessionMenu.Models) },
                )
            },
        ) { width ->
            ModelList(controls, width.coerceAtMost(348.dp), unavailableModels) { provider, model ->
                if (state.model == model && state.provider.equals(provider, true) && controls.pending?.menu != SessionMenu.Models) {
                    controls.dismiss()
                } else {
                    target = provider to model
                    applying = false
                    controls.selectModel(provider, model)
                }
            }
        }
        if (controls.canShow(SessionMenu.Reasoning)) {
            val level = reasoningEffortLabel(state.reasoningEffort)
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
                val choices = state.supportedReasoningEfforts.let { if (PERSISTENT_EFFORT in it) it else it + PERSISTENT_EFFORT }
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    controls.error?.let {
                        Text(it, Modifier.widthIn(max = 200.dp).background(scheme.surface, MaterialTheme.shapes.medium).padding(8.dp),
                            style = MaterialTheme.typography.labelMedium, color = scheme.error)
                    }
                    for ((index, effort) in choices.withIndex()) {
                        val supported = effort in state.supportedReasoningEfforts
                        FloatingChoice(
                            text = if (supported) reasoningEffortLabel(effort) else "持久 · 不支持",
                            checked = state.reasoningEffort == effort,
                            enabled = supported && controls.accepts(SessionMenu.Reasoning) && effort !in unavailableLevels,
                            order = choices.lastIndex - index,
                            modifier = Modifier.testTag("effort-$effort"),
                        ) {
                            if (effort == state.reasoningEffort && controls.pending?.menu != SessionMenu.Reasoning) {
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
        } else {
            Box(Modifier.widthIn(max = 80.dp)) {
                ChoiceButton(
                    "session-reasoning",
                    "思考",
                    "思考等级",
                    false,
                    issue = state.reasoningIssue ?: ControlIssue.Model,
                ) {}
            }
        }
        if (!state.canSwitchModel && controls.resetFirstTurn != null) {
            TextButton(
                enabled = controls.enabled,
                onClick = controls.resetFirstTurn,
                modifier = Modifier.testTag("first-model-reset").semantics { contentDescription = "恢复跟随 Bot" },
            ) { Text("跟随") }
        } else if (controls.recheck != null && (state.modelIssue?.canCheck == true || state.reasoningIssue?.canCheck == true)) {
            HermesIconButton(AppIconName.Refresh, "重新核对可用功能", controls.recheck, compact = true)
        }
        controls.summary?.let { summary ->
            ChoiceAnchor(
                controls,
                SessionMenu.Usage,
                Modifier.size(48.dp),
                button = {
                    UsageRing(summary) { controls.open(SessionMenu.Usage) }
                },
            ) { width -> ContextBreakdown(summary, Modifier.width(width.coerceAtMost(304.dp))) }
        }
    }
}

@Composable
private fun ChoiceButton(
    tag: String,
    label: String,
    description: String,
    enabled: Boolean,
    issue: ControlIssue? = null,
    onClick: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .testTag(tag)
            .then(if (tag == "session-model") Modifier.fillMaxWidth() else Modifier.widthIn(min = HandTarget))
            .semantics { contentDescription = if (issue == null) description else "$description，${issue.reason}" }
            .heightIn(min = HandTarget)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                color = ink,
                maxLines = 1,
                overflow = if (tag == "session-model") TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
            )
            if (issue != null) {
                Text(
                    issue.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (issue == null) AppIcon(name = AppIconName.ChevronDown, size = 13.dp, tint = ink)
    }
}

@Composable
private fun ModelSearch(field: TextFieldState) {
    val query = field.text
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(scheme.surfaceContainerHigh, CircleShape)
            .heightIn(min = HandTarget).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(painterResource(R.drawable.ic_session_search), null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
        BasicTextField(
            state = field,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            modifier = Modifier.weight(1f).testTag("model-search")
                .semantics { contentDescription = "搜索模型或服务商" },
            decorator = { inner ->
                Box(Modifier.fillMaxWidth().heightIn(min = HandTarget), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text("搜索模型或服务商", style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    inner()
                }
            },
        )
        if (query.isNotEmpty()) {
            IconButton({ field.clearText() }, Modifier.size(HandTarget)) {
                Icon(painterResource(R.drawable.ic_session_search_clear), "清空搜索", Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ModelList(
    controls: SessionChoiceControls,
    width: Dp,
    unavailable: Set<Pair<String, String>>,
    onSelect: (String, String) -> Unit,
) {
    val state = controls.state
    WatchOpenModelCatalog(controls.catalogWatch, controls.retry)
    val search = remember { TextFieldState() }
    val term = search.text.toString().trim()
    var collapsed by remember { mutableStateOf(emptySet<String>()) }
    var foldedMatches by remember(term) { mutableStateOf(emptySet<String>()) }
    val folded = if (term.isEmpty()) collapsed else foldedMatches
    val providers = remember(controls.catalog, term) {
        val allowed = controls.catalog?.selectableProviders().orEmpty().map { it.copy(models = it.models.distinct()) }
        filterModelCatalogProviders(ModelCatalogSnapshot(allowed), term)
    }
    val scheme = MaterialTheme.colorScheme
    val browse = rememberLazyListState()
    val matches = rememberLazyListState()
    val list = if (term.isEmpty()) browse else matches
    val density = LocalDensity.current
    var browseHeight by remember { mutableStateOf(0.dp) }
    var matchHeight by remember(term) { mutableStateOf(0.dp) }
    var browseEnd by remember { mutableStateOf(0.dp) }
    var matchEnd by remember(term) { mutableStateOf(0.dp) }

    // The popup grows upward. Hold both the header and the popup height while the rows below change.
    fun toggle(slug: String, hidden: Boolean) {
        val next = if (hidden) folded - slug else folded + slug
        val layout = list.layoutInfo
        val header = layout.visibleItemsInfo.firstOrNull { it.key == "provider/$slug" }
        val index = providers.indexOfFirst { it.slug == slug }
        if (index >= 0 && header != null) {
            val height = with(density) { layout.viewportSize.height.toDp() }
            val providersBelow = providers.lastIndex - index
            val itemsBelow = providers.drop(index).sumOf { if (it.slug in next) 0 else it.models.size }
            // A model has padding outside its 48dp touch area. Count each rounded pixel separately.
            val reserved = with(density) {
                val tab = HandTarget.roundToPx()
                val pill = tab + 2 * ModelRowGap.roundToPx()
                (layout.viewportSize.height - header.offset - header.size - tab * providersBelow - pill * itemsBelow)
                    .coerceAtLeast(0).toDp()
            }
            if (term.isEmpty()) {
                browseHeight = height
                browseEnd = reserved
            } else {
                matchHeight = height
                matchEnd = reserved
            }
            list.requestScrollToItem(header.index, -header.offset)
        }
        if (term.isEmpty()) collapsed = next else foldedMatches = next
    }
    // Reopening anchors the current model once. Search and live catalog changes never reset browsing.
    var positioned by remember { mutableStateOf(false) }
    LaunchedEffect(term) { if (term.isNotEmpty()) matches.scrollToItem(0) }
    LaunchedEffect(providers, term) {
        if (term.isEmpty() && !positioned && providers.isNotEmpty()) {
            positioned = true
            var index = 0
            for (provider in providers) {
                val selected = provider.models.indexOf(state.model)
                if (provider.slug.equals(state.provider, true) && selected >= 0) {
                    browse.scrollToItem(index + selected)
                    break
                }
                index += 1 + provider.models.size
            }
        }
    }
    Column(Modifier.width(width).padding(horizontal = 10.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { ModelSearch(search) }
            controls.catalog?.let { PickerQuotaButton(it, controls.catalogWatch) }
        }
        controls.error?.let { Text(it, Modifier.padding(6.dp), style = MaterialTheme.typography.labelMedium, color = scheme.error) }
        androidx.compose.foundation.layout.Spacer(Modifier.height(5.dp))
        if (term.isEmpty() && (controls.resetFirstTurn != null || !controls.firstTurn)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                controls.resetFirstTurn?.let { reset ->
                    TextButton(enabled = controls.enabled, onClick = reset, modifier = Modifier.testTag("first-model-reset")) {
                        Text("恢复跟随 Bot")
                    }
                }
                if (controls.toggleFast != null && state.canToggleFast) {
                    HermesFilterChip(label = "极速", selected = state.serviceTier == "fast",
                        enabled = controls.enabled, onClick = controls.toggleFast)
                } else if (!controls.firstTurn) {
                    val why = state.fastIssue ?: if (state.canToggleFast) ControlIssue.Busy else ControlIssue.Model
                    Text("极速 · ${why.reason}", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                }
            }
        }
        if (providers.isEmpty() && controls.loading) {
            Box(Modifier.padding(14.dp)) { ResponseWaitingDots(LocalPalette.current, "读取模型") }
        } else if (providers.isEmpty()) {
            Text(
                if (term.isNotEmpty()) "没有匹配的模型" else "暂无可选模型",
                modifier = Modifier.padding(14.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxWidth().heightIn(min = if (term.isEmpty()) browseHeight else matchHeight).testTag("model-list"),
                contentPadding = PaddingValues(bottom = if (term.isEmpty()) browseEnd else matchEnd),
            ) {
                for (provider in providers) {
                    val slug = provider.slug
                    val hidden = slug in folded
                    stickyHeader(key = "provider/$slug") {
                        val angle by androidx.compose.animation.core.animateFloatAsState(
                            targetValue = if (hidden) -90f else 0f,
                            animationSpec = if (rememberReducedMotion()) androidx.compose.animation.core.snap()
                                else androidx.compose.animation.core.tween(165),
                            label = "provider disclosure",
                        )
                        Row(
                            Modifier.fillMaxWidth().background(scheme.surface).clip(CircleShape)
                                .testTag("provider-$slug")
                                .semantics { stateDescription = if (hidden) "已折叠" else "已展开" }
                                .clickable(role = Role.Button, onClickLabel = if (hidden) "展开" else "折叠") {
                                    toggle(slug, hidden)
                                }.heightIn(min = HandTarget).padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(provider.name.ifBlank { slug }, Modifier.weight(1f), color = scheme.primary,
                                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Text(provider.models.size.toString(), style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant)
                            Icon(painterResource(R.drawable.ic_chevron_down), null,
                                Modifier.size(17.dp).rotate(angle), tint = scheme.onSurfaceVariant)
                        }
                    }
                    if (!hidden) {
                        items(provider.models, key = { "model/${slug.length}:$slug$it" }) { model ->
                            OptionPill(
                                text = model,
                                checked = state.model == model && slug.equals(state.provider, true),
                                wide = true,
                                enabled = controls.accepts(SessionMenu.Models) && state.canSwitchModel && (slug to model) !in unavailable,
                                modifier = Modifier.fillMaxWidth().testTag("model-$slug/$model"),
                            ) { onSelect(slug, model) }
                        }
                    }
                }
            }
        }
    }
}

private val ModelRowGap = 2.dp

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
            .padding(vertical = ModelRowGap)
            .heightIn(min = HandTarget)
            .clip(CircleShape)
            .background(if (checked) scheme.primaryContainer else scheme.surfaceContainerHigh.copy(alpha = .45f))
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
                    scheme.onSurface.copy(alpha = .38f)
                } else if (checked) {
                    scheme.onPrimaryContainer
                } else {
                    scheme.onSurface
                },
        )
        if (checked) AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.primary)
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
            .size(HandTarget)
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
