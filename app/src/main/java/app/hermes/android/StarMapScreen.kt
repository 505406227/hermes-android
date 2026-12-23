package app.hermes.android

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot

/**
 * Interactive native Compose Star Map / Memory Graph (`/journey`, `/learning`, `/memory-graph`):
 * - Pan & pinch-zoom canvas with radial time rings, edges, skill stars & memory gems
 * - Timeline growth replay scrubber with Play / Pause
 * - Search, kind, state, and category filters
 * - Node inspector / editor / delete (explicitly distinguishing skill archive vs memory permanent delete)
 *   and linked session navigation
 * - Strictly separated **Share Layout (HML v3 — layout metadata ONLY, zero memory prose)**
 *   vs **Explicit Confirmed Raw Export (includes personal memory prose)**
 */
@Composable
internal fun StarMapScreen(
    profile: String,
    label: String,
    client: MemoryEditorClient,
    onOpenSession: ((String) -> Unit)? = null,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    var liveGraph by remember(profile) { mutableStateOf<StarMapGraph?>(null) }
    var importedPreview by remember(profile) { mutableStateOf<StarMapGraph?>(null) }
    var loading by remember(profile) { mutableStateOf(true) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var filter by remember(profile) { mutableStateOf(StarMapFilter()) }
    var playing by remember(profile) { mutableStateOf(false) }
    var selectedNodeId by remember(profile) { mutableStateOf<String?>(null) }
    var showLayoutShareDialog by remember(profile) { mutableStateOf(false) }
    var showRawExportDialog by remember(profile) { mutableStateOf(false) }

    var panX by remember(profile) { mutableFloatStateOf(0f) }
    var panY by remember(profile) { mutableFloatStateOf(0f) }
    var zoom by remember(profile) { mutableFloatStateOf(1f) }

    fun loadGraph() {
        scope.launch {
            loading = true
            error = null
            try {
                liveGraph = client.getLearningGraph(profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法加载记忆星图"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, client) { loadGraph() }

    LaunchedEffect(playing) {
        if (!playing) return@LaunchedEffect
        if (filter.timelineProgress >= 0.99f) {
            filter = filter.copy(timelineProgress = 0f)
        }
        while (playing) {
            delay(50L)
            val next = (filter.timelineProgress + 0.015f).coerceAtMost(1f)
            filter = filter.copy(timelineProgress = next)
            if (next >= 1f) playing = false
        }
    }

    val activeSource = importedPreview ?: liveGraph ?: StarMapGraph()
    val filteredGraph = remember(activeSource, filter) { filterStarMapGraph(activeSource, filter) }
    val layout = remember(activeSource) { computeStarMapLayout(activeSource) }
    val selectedNode = remember(activeSource, selectedNodeId) { activeSource.nodes.find { it.id == selectedNodeId } }
    val isPreviewMode = importedPreview != null

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .navigationBarsPadding(),
    ) {
        HermesPageTopBar("记忆星图 · $label", onBack) {
            HermesIconButton(
                icon = AppIconName.Share,
                contentDescription = "分享星图布局 (HML v3)",
                onClick = { showLayoutShareDialog = true },
            )
            HermesIconButton(
                icon = AppIconName.Download,
                contentDescription = "导出原始记忆数据",
                onClick = { showRawExportDialog = true },
            )
            HermesIconButton(
                icon = AppIconName.Refresh,
                contentDescription = "刷新星图",
                enabled = !loading,
                onClick = ::loadGraph,
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isPreviewMode) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsNoticeCard(
                        text = "当前正在预览导入的 HML v3 布局（仅结构，不含个人记忆正文）",
                        tone = HermesBadgeTone.Primary,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "返回实时星图",
                        style = HermesButtonStyle.Tonal,
                        onClick = {
                            importedPreview = null
                            selectedNodeId = null
                        },
                    )
                }
            }

            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            OutlinedTextField(
                value = filter.query,
                onValueChange = { filter = filter.copy(query = it) },
                placeholder = { Text("搜索技能或记忆节点…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesFilterChip(
                    label = "全部",
                    selected = filter.kind == null,
                    count = activeSource.nodes.size,
                    onClick = { filter = filter.copy(kind = null) },
                )
                HermesFilterChip(
                    label = "技能",
                    selected = filter.kind == StarMapNodeKind.SKILL,
                    count = activeSource.nodes.count { it.kind == StarMapNodeKind.SKILL },
                    onClick = { filter = filter.copy(kind = StarMapNodeKind.SKILL) },
                )
                HermesFilterChip(
                    label = "记忆",
                    selected = filter.kind == StarMapNodeKind.MEMORY,
                    count = activeSource.nodes.count { it.kind == StarMapNodeKind.MEMORY },
                    onClick = { filter = filter.copy(kind = StarMapNodeKind.MEMORY) },
                )
                StarMapNodeState.entries.forEach { state ->
                    HermesFilterChip(
                        label = state.label,
                        selected = filter.state == state,
                        onClick = { filter = filter.copy(state = if (filter.state == state) null else state) },
                    )
                }
            }

            if (activeSource.clusters.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HermesFilterChip(
                        label = "全部分类",
                        selected = filter.category == null,
                        onClick = { filter = filter.copy(category = null) },
                    )
                    activeSource.clusters.forEach { cluster ->
                        HermesFilterChip(
                            label = cluster.category.ifBlank { "未分类" },
                            selected = filter.category == cluster.category,
                            count = cluster.count,
                            onClick = {
                                filter = filter.copy(category = if (filter.category == cluster.category) null else cluster.category)
                            },
                        )
                    }
                }
            }
        }

        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
        ) {
            if (loading && liveGraph == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    SettingsProgress()
                }
            } else if (filteredGraph.nodes.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (activeSource.nodes.isEmpty()) "当前 Bot 尚无学习技能或记忆节点" else "没有符合筛选条件的星图节点",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                StarMapCanvas(
                    graph = filteredGraph,
                    layout = layout,
                    selectedNodeId = selectedNodeId,
                    panX = panX,
                    panY = panY,
                    zoom = zoom,
                    onTransform = { dx, dy, scaleFactor ->
                        zoom = (zoom * scaleFactor).coerceIn(0.45f, 4.0f)
                        panX += dx
                        panY += dy
                    },
                    onSelectNode = { nodeId -> selectedNodeId = nodeId },
                )
            }

            // Zoom & Fit overlay controls
            Row(
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HermesButton(
                    text = "-",
                    style = HermesButtonStyle.Tonal,
                    onClick = { zoom = (zoom / 1.25f).coerceIn(0.45f, 4.0f) },
                )
                HermesButton(
                    text = "+",
                    style = HermesButtonStyle.Tonal,
                    onClick = { zoom = (zoom * 1.25f).coerceIn(0.45f, 4.0f) },
                )
                HermesButton(
                    text = "重置视角",
                    style = HermesButtonStyle.Tonal,
                    onClick = {
                        panX = 0f
                        panY = 0f
                        zoom = 1f
                    },
                )
            }
        }

        // Timeline Growth Replay Scrubber
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesIconButton(
                    icon = if (playing) AppIconName.Stop else AppIconName.Play,
                    contentDescription = if (playing) "暂停生长回放" else "播放生长回放",
                    compact = true,
                    onClick = { playing = !playing },
                )
                Text(
                    text = "生长回放",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                val currentTs =
                    if (layout.maxTimestamp > layout.minTimestamp) {
                        layout.minTimestamp +
                            ((layout.maxTimestamp - layout.minTimestamp) * filter.timelineProgress.toDouble()).toLong()
                    } else {
                        layout.maxTimestamp
                    }
                Text(
                    text = "${filteredGraph.nodes.size}/${activeSource.nodes.size} · ${formatStarMapEpochDate(currentTs)}",
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Slider(
                value = filter.timelineProgress,
                onValueChange = {
                    playing = false
                    filter = filter.copy(timelineProgress = it)
                },
                valueRange = 0f..1f,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    selectedNode?.let { node ->
        StarMapNodeInspectorSheet(
            profile = profile,
            node = node,
            graph = activeSource,
            readOnlyPreview = isPreviewMode,
            client = client,
            onFocusNode = { selectedNodeId = it },
            onOpenSession = onOpenSession,
            onMutated = {
                selectedNodeId = null
                loadGraph()
            },
            onDismiss = { selectedNodeId = null },
        )
    }

    if (showLayoutShareDialog) {
        StarMapLayoutShareDialog(
            graph = activeSource,
            onImportPreview = { decoded ->
                importedPreview = decoded
                selectedNodeId = null
                showLayoutShareDialog = false
            },
            onDismiss = { showLayoutShareDialog = false },
        )
    }

    if (showRawExportDialog) {
        StarMapRawExportDialog(
            graph = activeSource,
            onDismiss = { showRawExportDialog = false },
        )
    }
}

@Composable
private fun StarMapCanvas(
    graph: StarMapGraph,
    layout: StarMapLayout,
    selectedNodeId: String?,
    panX: Float,
    panY: Float,
    zoom: Float,
    onTransform: (dx: Float, dy: Float, scale: Float) -> Unit,
    onSelectNode: (String?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val ringColor = scheme.outlineVariant.copy(alpha = 0.35f)
    val edgeColor = scheme.outline.copy(alpha = 0.32f)
    val highlightEdgeColor = scheme.primary.copy(alpha = 0.85f)
    val skillColor = scheme.primary
    val memoryColor = scheme.tertiary
    val profileMemColor = scheme.secondary
    val archivedColor = scheme.outline
    val pinnedHalo = semantic.warning
    val latestGraph by rememberUpdatedState(graph)
    val latestLayout by rememberUpdatedState(layout)
    val latestPanX by rememberUpdatedState(panX)
    val latestPanY by rememberUpdatedState(panY)
    val latestZoom by rememberUpdatedState(zoom)
    val latestTransform by rememberUpdatedState(onTransform)
    val latestSelect by rememberUpdatedState(onSelectNode)

    Canvas(
        modifier =
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        latestTransform(pan.x, pan.y, gestureZoom)
                    }
                }.pointerInput(Unit) {
                    detectTapGestures { tap ->
                        val g = latestGraph
                        val lay = latestLayout
                        val z = latestZoom
                        val cx = size.width / 2f + latestPanX
                        val cy = size.height / 2f + latestPanY
                        val hit =
                            g.nodes.minByOrNull { node ->
                                val pt = lay.positions[node.id] ?: return@minByOrNull Float.MAX_VALUE
                                val sx = cx + pt.x * z
                                val sy = cy + pt.y * z
                                hypot(tap.x - sx, tap.y - sy)
                            }
                        val pt = hit?.let { lay.positions[it.id] }
                        if (hit != null && pt != null) {
                            val sx = cx + pt.x * z
                            val sy = cy + pt.y * z
                            val hitRadius = (pt.radius * z).coerceAtLeast(36f)
                            latestSelect(if (hypot(tap.x - sx, tap.y - sy) <= hitRadius) hit.id else null)
                        } else {
                            latestSelect(null)
                        }
                    }
                },
    ) {
        val center = Offset(size.width / 2f + panX, size.height / 2f + panY)
        val dashed = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)

        // Concentric time-axis rings
        layout.rings.forEach { ring ->
            drawCircle(
                color = ringColor,
                radius = ring.radius * zoom,
                center = center,
                style = Stroke(width = 1.5f, pathEffect = dashed),
            )
        }

        // Edges
        graph.edges.forEach { edge ->
            val src = layout.positions[edge.source] ?: return@forEach
            val dst = layout.positions[edge.target] ?: return@forEach
            val connected = selectedNodeId != null && (edge.source == selectedNodeId || edge.target == selectedNodeId)
            drawLine(
                color = if (connected) highlightEdgeColor else edgeColor,
                start = Offset(center.x + src.x * zoom, center.y + src.y * zoom),
                end = Offset(center.x + dst.x * zoom, center.y + dst.y * zoom),
                strokeWidth = if (connected) 3f else 1.5f,
            )
        }

        // Nodes
        graph.nodes.forEach { node ->
            val pt = layout.positions[node.id] ?: return@forEach
            val pos = Offset(center.x + pt.x * zoom, center.y + pt.y * zoom)
            val r = (pt.radius * zoom).coerceIn(7f, 44f)
            val isSelected = node.id == selectedNodeId
            val baseColor =
                when {
                    node.state == StarMapNodeState.ARCHIVED || node.state == StarMapNodeState.DISABLED -> archivedColor
                    node.kind == StarMapNodeKind.MEMORY && node.memorySource == StarMapMemorySource.PROFILE -> profileMemColor
                    node.kind == StarMapNodeKind.MEMORY -> memoryColor
                    else -> skillColor
                }

            if (isSelected) {
                drawCircle(
                    color = baseColor.copy(alpha = 0.25f),
                    radius = r + 10f,
                    center = pos,
                )
            }
            if (node.pinned) {
                drawCircle(
                    color = pinnedHalo,
                    radius = r + 4.5f,
                    center = pos,
                    style = Stroke(width = 2.5f),
                )
            }

            if (node.kind == StarMapNodeKind.MEMORY) {
                val diamond =
                    Path().apply {
                        moveTo(pos.x, pos.y - r)
                        lineTo(pos.x + r, pos.y)
                        lineTo(pos.x, pos.y + r)
                        lineTo(pos.x - r, pos.y)
                        close()
                    }
                drawPath(path = diamond, color = baseColor)
                drawPath(path = diamond, color = Color.White.copy(alpha = 0.55f), style = Stroke(width = 1.5f))
            } else {
                drawCircle(color = baseColor, radius = r, center = pos)
                if (node.state == StarMapNodeState.DRAFT) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.85f),
                        radius = r,
                        center = pos,
                        style = Stroke(width = 2f, pathEffect = dashed),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StarMapNodeInspectorSheet(
    profile: String,
    node: StarMapNode,
    graph: StarMapGraph,
    readOnlyPreview: Boolean,
    client: MemoryEditorClient,
    onFocusNode: (String) -> Unit,
    onOpenSession: ((String) -> Unit)?,
    onMutated: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var detail by remember(node.id) { mutableStateOf<StarMapNodeDetail?>(null) }
    var editing by remember(node.id) { mutableStateOf(false) }
    var draftContent by remember(node.id) { mutableStateOf("") }
    var confirmDelete by remember(node.id) { mutableStateOf(false) }
    var loading by remember(node.id) { mutableStateOf(!readOnlyPreview) }
    var busy by remember(node.id) { mutableStateOf(false) }
    var error by remember(node.id) { mutableStateOf<String?>(null) }

    val neighbors =
        remember(graph, node.id) {
            val ids =
                graph.edges
                    .mapNotNull { e ->
                        when {
                            e.source == node.id -> e.target
                            e.target == node.id -> e.source
                            else -> null
                        }
                    }.toSet()
            graph.nodes.filter { it.id in ids }
        }

    LaunchedEffect(node.id, profile, readOnlyPreview) {
        if (readOnlyPreview) return@LaunchedEffect
        loading = true
        error = null
        try {
            val loaded = client.getLearningNode(profile, node.id)
            detail = loaded
            draftContent = loaded.content
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            error = err.message ?: "无法读取节点正文"
        } finally {
            loading = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = node.label,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                HermesTonalBadge(
                    text = if (node.kind == StarMapNodeKind.MEMORY) node.memorySource.fileName.ifBlank { "记忆" } else "技能",
                    tone = if (node.kind == StarMapNodeKind.MEMORY) HermesBadgeTone.Tertiary else HermesBadgeTone.Primary,
                    tabular = false,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                HermesTonalBadge(node.state.label, tone = HermesBadgeTone.Neutral, tabular = false)
                if (node.category.isNotBlank()) {
                    HermesTonalBadge(node.category, tone = HermesBadgeTone.Secondary, tabular = false)
                }
                if (node.pinned) {
                    HermesTonalBadge("已固定", tone = HermesBadgeTone.Warning, tabular = false)
                }
                if (node.kind == StarMapNodeKind.SKILL) {
                    HermesTonalBadge("使用 ${node.useCount} 次", tone = HermesBadgeTone.Neutral)
                }
            }

            val linkedSession = detail?.linkedSessionId ?: node.linkedSessionId
            if (!linkedSession.isNullOrBlank() && onOpenSession != null) {
                HermesButton(
                    text = "跳转到关联会话",
                    leadingIcon = AppIconName.Branch,
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        onDismiss()
                        onOpenSession(linkedSession)
                    },
                )
            }

            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            if (readOnlyPreview) {
                SettingsNoticeCard("导入的 HML v3 布局预览不包含正文内容，也不支持编辑或删除。")
            } else if (loading) {
                SettingsProgress()
            } else if (editing) {
                OutlinedTextField(
                    value = draftContent,
                    onValueChange = { draftContent = it },
                    label = { Text(if (node.kind == StarMapNodeKind.SKILL) "编辑 SKILL.md" else "编辑记忆条目") },
                    textStyle = HermesCodeTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    minLines = 6,
                    maxLines = 14,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    HermesButton("取消", style = HermesButtonStyle.Text, enabled = !busy, onClick = { editing = false })
                    Spacer(Modifier.width(8.dp))
                    HermesButton(
                        text = if (busy) "保存中…" else "保存更改",
                        enabled = !busy && draftContent.isNotBlank(),
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                try {
                                    client.updateLearningNode(profile, node.id, draftContent)
                                    onMutated()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    error = err.message ?: "保存失败"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    )
                }
            } else {
                val body = detail?.content.orEmpty()
                if (body.isNotBlank()) {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                .padding(12.dp),
                    ) {
                        Text(
                            text = body,
                            style = HermesCodeTextStyle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                if (neighbors.isNotEmpty()) {
                    SettingsSectionHeader("关联节点（${neighbors.size}）")
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        neighbors.forEach { n ->
                            HermesFilterChip(
                                label = n.label,
                                selected = false,
                                onClick = { onFocusNode(n.id) },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "编辑内容",
                        leadingIcon = AppIconName.Edit,
                        style = HermesButtonStyle.Tonal,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        onClick = { editing = true },
                    )
                    HermesButton(
                        text = if (node.kind == StarMapNodeKind.SKILL) "归档技能" else "删除记忆",
                        leadingIcon = if (node.kind == StarMapNodeKind.SKILL) AppIconName.Archive else AppIconName.Trash,
                        style = HermesButtonStyle.Danger,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        onClick = { confirmDelete = true },
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        val isSkill = node.kind == StarMapNodeKind.SKILL
        AlertDialog(
            onDismissRequest = { if (!busy) confirmDelete = false },
            title = { Text(if (isSkill) "归档技能 ${node.label}？" else "永久删除该记忆条目？") },
            text = {
                Text(
                    if (isSkill) {
                        "归档后该技能不会自动加载，但随时可通过技能养护器（/curator restore）恢复。已固定技能需先取消固定。"
                    } else {
                        "删除后该条目将从 ${node.memorySource.fileName.ifBlank { "MEMORY.md" }} 永久移除，无法撤销。"
                    },
                )
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmDelete = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            try {
                                client.deleteLearningNode(profile, node.id)
                                confirmDelete = false
                                onMutated()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                confirmDelete = false
                                error = err.message ?: "操作失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text(if (isSkill) "确认归档" else "确认永久删除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

/**
 * HML v3 Layout-Only Share & Import dialog:
 * strictly encodes ONLY layout metadata, NEVER personal memory prose.
 */
@Composable
private fun StarMapLayoutShareDialog(
    graph: StarMapGraph,
    onImportPreview: (StarMapGraph) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var tab by remember { mutableStateOf(0) } // 0=生成分享码, 1=导入布局码
    val encoded = remember(graph) { StarMapShareCodec.encode(graph) }
    var importText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("分享星图布局 (HML v3)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HermesSegmentedControl(
                    options = listOf("分享布局码", "导入预览"),
                    selectedIndex = tab,
                    onSelect = { tab = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (tab == 0) {
                    SettingsNoticeCard(
                        text = "隐私保护：HML v3 分享码仅包含节点类型、相对时间位置、使用次数/状态/固定标记、≤64 字标题、分类与连线，绝不包含个人记忆正文。",
                        tone = HermesBadgeTone.Success,
                    )
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 160.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                    ) {
                        Text(encoded, style = HermesCodeTextStyle)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HermesButton(
                            text = "复制 HML 码",
                            leadingIcon = AppIconName.Copy,
                            style = HermesButtonStyle.Tonal,
                            modifier = Modifier.weight(1f),
                            onClick = { copyTextWithToast(context, "Hermes 星图布局码", encoded, "已复制 HML v3 布局码") },
                        )
                        HermesButton(
                            text = "系统分享",
                            leadingIcon = AppIconName.Share,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val intent =
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, encoded)
                                    }
                                context.startActivity(Intent.createChooser(intent, "分享星图布局"))
                            },
                        )
                    }
                } else {
                    importError?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                    OutlinedTextField(
                        value = importText,
                        onValueChange = {
                            importText = it
                            importError = null
                        },
                        label = { Text("粘贴 HML v3 分享码") },
                        placeholder = { Text("HML...") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        confirmButton = {
            if (tab == 1) {
                TextButton(
                    enabled = importText.isNotBlank(),
                    onClick = {
                        try {
                            val decoded = StarMapShareCodec.decode(importText)
                            onImportPreview(decoded)
                        } catch (err: StarMapShareCodeException) {
                            importError = err.message ?: "无效的 HML v3 分享码"
                        }
                    },
                ) { Text("解析预览") }
            }
        },
    )
}

/**
 * Strictly separated Raw Export dialog requiring explicit user confirmation because it includes
 * personal `MEMORY.md` / `USER.md` prose.
 */
@Composable
private fun StarMapRawExportDialog(
    graph: StarMapGraph,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var confirmed by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出原始星图与记忆数据") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsNoticeCard(
                    text =
                        "高敏感隐私提醒：原始 JSON 导出将包含你的个人 MEMORY.md 与 USER.md 完整正文（共 ${graph.memory.size} 条），请勿公开分享！" +
                            "如需分享星图结构，请改用“分享星图布局 (HML v3)”。",
                    tone = HermesBadgeTone.Danger,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = confirmed, onCheckedChange = { confirmed = it })
                    Text(
                        text = "我已确认此次导出包含个人记忆原文，并仅用于个人备份",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(
                enabled = confirmed,
                onClick = {
                    val raw = formatRawStarMapExportJson(graph)
                    copyTextWithToast(context, "Hermes 原始记忆备份", raw, "已复制原始 JSON 备份到剪贴板")
                    onDismiss()
                },
            ) { Text("确认导出 JSON") }
        },
    )
}

internal fun formatStarMapEpochDate(rawEpoch: Long): String {
    if (rawEpoch <= 0L) return "全部时间"
    val millis = if (rawEpoch > 10_000_000_000L) rawEpoch else rawEpoch * 1000L
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(millis))
}
