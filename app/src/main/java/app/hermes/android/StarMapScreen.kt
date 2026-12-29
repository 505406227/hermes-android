package app.hermes.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    SelfAppControlGuard.ProtectScreen()
    key(profile, client) {
        StarMapContent(profile, label, client, onOpenSession, onBack)
    }
}

private class PreparedStarMap(
    val graph: StarMapGraph,
    val layout: StarMapLayout,
) {
    val skills = graph.nodes.count { it.kind == StarMapNodeKind.SKILL }
}

private val emptyMapScene = PreparedStarMap(StarMapGraph(), computeStarMapLayout(StarMapGraph()))

private suspend fun prepareStarMap(graph: StarMapGraph): PreparedStarMap =
    withContext(Dispatchers.Default) {
        PreparedStarMap(graph, computeStarMapLayout(graph) { ensureActive() })
    }

private class StarMapFrame(
    val graph: StarMapGraph,
    val filter: StarMapFilter,
    val lines: FloatArray? = null,
)

private fun buildStarMapFrame(
    scene: PreparedStarMap,
    filter: StarMapFilter,
): StarMapFrame {
    val visible = if (filter == StarMapFilter()) scene.graph else filterStarMapGraph(scene.graph, filter)
    if (visible.edges.size < 512) return StarMapFrame(visible, filter)
    val buffer = FloatArray(visible.edges.size * 4)
    var written = 0
    val positions = scene.layout.positions
    for (edge in visible.edges) {
        val start = positions[edge.source] ?: continue
        val end = positions[edge.target] ?: continue
        buffer[written++] = start.x
        buffer[written++] = start.y
        buffer[written++] = end.x
        buffer[written++] = end.y
    }
    val lines = if (written == buffer.size) buffer else buffer.copyOf(written)
    return StarMapFrame(visible, filter, lines)
}

@Composable
private fun rememberStarMapFrame(
    scene: PreparedStarMap,
    filter: StarMapFilter,
): StarMapFrame? {
    if (scene.graph.nodes.size <= 160 && scene.graph.edges.size < 512) {
        return remember(scene, filter) { buildStarMapFrame(scene, filter) }
    }
    var frame by remember(scene) { mutableStateOf<StarMapFrame?>(null) }
    val requested by rememberUpdatedState(filter)
    // Keep each frame coherent. During playback only the newest waiting filter needs to run.
    LaunchedEffect(scene) {
        snapshotFlow { requested }.conflate().collect { next ->
            val rendered = withContext(Dispatchers.Default) { buildStarMapFrame(scene, next) }
            if (requested == next) frame = rendered
        }
    }
    return frame
}

@Composable
private fun StarMapContent(
    profile: String,
    label: String,
    client: MemoryEditorClient,
    onOpenSession: ((String) -> Unit)?,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var liveGraph by remember(profile) { mutableStateOf<PreparedStarMap?>(null) }
    var importedPreview by remember(profile) { mutableStateOf<PreparedStarMap?>(null) }
    var loading by remember(profile) { mutableStateOf(true) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    val liveFilter = remember { mutableStateOf(StarMapFilter()) }
    val previewFilter = remember(importedPreview) { mutableStateOf(StarMapFilter()) }
    var filter by (if (importedPreview == null) liveFilter else previewFilter)
    var playing by remember(profile) { mutableStateOf(false) }
    var selectedNodeId by remember(profile) { mutableStateOf<String?>(null) }
    var showLayoutShareDialog by remember(profile) { mutableStateOf(false) }
    var showRawExportDialog by remember(profile) { mutableStateOf(false) }

    var panX by remember(profile) { mutableFloatStateOf(0f) }
    var panY by remember(profile) { mutableFloatStateOf(0f) }
    var zoom by remember(profile) { mutableFloatStateOf(1f) }
    var loadJob by remember { mutableStateOf<Job?>(null) }
    var loadGeneration by remember { mutableIntStateOf(0) }

    fun loadGraph() {
        loadJob?.cancel()
        val token = ++loadGeneration
        loading = true
        error = null
        liveGraph = null
        showRawExportDialog = false
        if (importedPreview == null) {
            selectedNodeId = null
            playing = false
        }
        val job =
            scope.launch {
                try {
                    val graph = client.getLearningGraph(profile)
                    if (token != loadGeneration) return@launch
                    val prepared = prepareStarMap(graph)
                    if (token != loadGeneration) return@launch
                    liveFilter.value = liveFilter.value.forRefreshedGraph(graph)
                    liveGraph = prepared
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    if (token == loadGeneration) {
                        error = err.message ?: "无法加载记忆星图"
                    }
                } finally {
                    if (token == loadGeneration) loading = false
                    if (loadJob === coroutineContext[Job]) loadJob = null
                }
            }
        loadJob = job
    }

    LaunchedEffect(profile, client) { loadGraph() }

    val active = importedPreview ?: liveGraph ?: emptyMapScene
    val activeSource = active.graph
    val layout = active.layout
    val hasTimeline = layout.maxTimestamp > layout.minTimestamp
    val frame = rememberStarMapFrame(active, filter)
    val renderedFilter by rememberUpdatedState(frame?.filter)
    LaunchedEffect(active, playing, hasTimeline) {
        if (!playing) return@LaunchedEffect
        if (!hasTimeline) {
            playing = false
            return@LaunchedEffect
        }
        if (filter.timelineProgress >= 1f) {
            filter = filter.copy(timelineProgress = 0f)
        }
        while (playing) {
            delay(50L)
            if (!playing) break
            // Do not outrun the worker on a large graph, or it might never publish a frame.
            if (renderedFilter != filter) continue
            val next = (filter.timelineProgress + 0.015f).coerceAtMost(1f)
            filter = filter.copy(timelineProgress = next)
            if (next >= 1f) playing = false
        }
    }

    val pendingFrame = frame?.filter != filter
    val filteredGraph = frame?.graph ?: emptyMapScene.graph
    val selectedNode = remember(active, selectedNodeId) { selectedNodeId?.let { id -> activeSource.nodes.find { it.id == id } } }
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
                contentDescription = "分享星图布局",
                onClick = { showLayoutShareDialog = true },
            )
            HermesIconButton(
                icon = AppIconName.Download,
                contentDescription = "导出原始记忆数据",
                enabled = !isPreviewMode && liveGraph != null && !loading,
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
                        text = "正在预览导入的布局（仅结构，不含记忆正文）",
                        tone = HermesBadgeTone.Primary,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "返回实时星图",
                        style = HermesButtonStyle.Tonal,
                        onClick = {
                            playing = false
                            importedPreview = null
                            selectedNodeId = null
                        },
                    )
                }
            }

            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            CatalogSearchBar(
                query = filter.query,
                onQueryChange = { filter = filter.copy(query = it) },
                placeholder = "搜索技能或记忆节点",
                inputModifier = Modifier.testTag("star-map-search"),
                onSearch = { focus.clearFocus() },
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
                    count = active.skills,
                    onClick = { filter = filter.copy(kind = StarMapNodeKind.SKILL) },
                )
                HermesFilterChip(
                    label = "记忆",
                    selected = filter.kind == StarMapNodeKind.MEMORY,
                    count = activeSource.nodes.size - active.skills,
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
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        HermesFilterChip(
                            label = "全部分类",
                            selected = filter.category == null,
                            onClick = { filter = filter.copy(category = null) },
                        )
                    }
                    items(activeSource.clusters) { cluster ->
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
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            if (frame == null || loading && !isPreviewMode) {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    HermesShimmerList(count = 4, lines = 2)
                }
            } else if (!isPreviewMode && liveGraph == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    HermesButton("重新加载星图", onClick = ::loadGraph)
                }
            } else if (pendingFrame && !playing) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("正在筛选节点…")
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
                    frame = frame,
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
                    onTouch = { playing = false },
                    onSelectNode = { nodeId ->
                        if (frame.filter == filter) {
                            if (nodeId != null) playing = false
                            selectedNodeId = nodeId
                        }
                    },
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

        val readingFrame = playing && frame != null
        val progress = if (readingFrame) frame.filter.timelineProgress else filter.timelineProgress
        val updating = pendingFrame && !readingFrame
        val currentTs = starMapTimelineCutoff(layout.minTimestamp, layout.maxTimestamp, progress)
        val date = remember(currentTs) { formatStarMapEpochDate(currentTs) }
        val count = filteredGraph.nodes.size
        val total = activeSource.nodes.size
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
                    icon = if (playing) AppIconName.Pause else AppIconName.Play,
                    enabled = hasTimeline,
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
                Text(
                    text = if (updating) "正在筛选 · $date" else "$count/$total · $date",
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Slider(
                value = progress,
                onValueChange = {
                    playing = false
                    filter = filter.copy(timelineProgress = it)
                },
                enabled = hasTimeline,
                colors =
                    SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    ),
                valueRange = 0f..1f,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag("star-map-timeline")
                        .semantics {
                            contentDescription = "星图回放时间"
                            stateDescription = if (updating) "$date，正在筛选" else "$date，显示 $count 个节点，共 $total 个"
                        },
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
            onAccessDenied = { message ->
                selectedNodeId = null
                liveGraph = null
                playing = false
                showRawExportDialog = false
                error = message
            },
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
            graph = activeSource.takeIf { it.nodes.isNotEmpty() },
            onImportPreview = { decoded ->
                playing = false
                importedPreview = decoded
                selectedNodeId = null
                showLayoutShareDialog = false
            },
            onDismiss = { showLayoutShareDialog = false },
        )
    }

    if (showRawExportDialog && !isPreviewMode && liveGraph != null && !loading) {
        StarMapRawExportDialog(
            label = label,
            graph = activeSource,
            onDismiss = { showRawExportDialog = false },
        )
    }
}

@Composable
private fun StarMapCanvas(
    frame: StarMapFrame,
    layout: StarMapLayout,
    selectedNodeId: String?,
    panX: Float,
    panY: Float,
    zoom: Float,
    onTransform: (dx: Float, dy: Float, scale: Float) -> Unit,
    onTouch: () -> Unit,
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
    val graph = frame.graph
    val linePaint =
        remember(edgeColor) {
            android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = edgeColor.toArgb() }
        }
    val latestFrame by rememberUpdatedState(frame)
    val latestTouch by rememberUpdatedState(onTouch)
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
                .testTag("star-map-canvas")
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, gestureZoom, _ ->
                        latestTransform(pan.x, pan.y, gestureZoom)
                    }
                }.pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        val pressed = latestFrame
                        val lay = latestLayout
                        val z = latestZoom
                        val cx = size.width / 2f + latestPanX
                        val cy = size.height / 2f + latestPanY
                        latestTouch()
                        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                        up.consume()
                        // A touch belongs to the frame under the finger, never to a later replay step.
                        if (pressed !== latestFrame || lay !== latestLayout) return@awaitEachGesture
                        val tap = down.position
                        val g = pressed.graph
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

        // Batch dense edge geometry on Android. Pan and zoom only change the canvas transform.
        val lines = frame.lines
        if (lines != null) {
            drawIntoCanvas { canvas ->
                val target = canvas.nativeCanvas
                val checkpoint = target.save()
                try {
                    target.translate(center.x, center.y)
                    target.scale(zoom, zoom)
                    linePaint.strokeWidth = 1.5f / zoom
                    target.drawLines(lines, linePaint)
                } finally {
                    target.restoreToCount(checkpoint)
                }
            }
        }
        if (lines == null || selectedNodeId != null) {
            graph.edges.forEach { edge ->
                val connected = selectedNodeId != null && (edge.source == selectedNodeId || edge.target == selectedNodeId)
                if (lines != null && !connected) return@forEach
                val src = layout.positions[edge.source] ?: return@forEach
                val dst = layout.positions[edge.target] ?: return@forEach
                drawLine(
                    color = if (connected) highlightEdgeColor else edgeColor,
                    start = Offset(center.x + src.x * zoom, center.y + src.y * zoom),
                    end = Offset(center.x + dst.x * zoom, center.y + dst.y * zoom),
                    strokeWidth = if (connected) 3f else 1.5f,
                )
            }
        }

        val diamond = Path()
        val diamondOutline = Stroke(width = 1.5f)
        graph.nodes.forEach { node ->
            val pt = layout.positions[node.id] ?: return@forEach
            val pos = Offset(center.x + pt.x * zoom, center.y + pt.y * zoom)
            val r = (pt.radius * zoom).coerceIn(7f, 44f)
            val margin = r + 11f
            if (pos.x < -margin || pos.x > size.width + margin || pos.y < -margin || pos.y > size.height + margin) return@forEach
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
                diamond.reset()
                diamond.moveTo(pos.x, pos.y - r)
                diamond.lineTo(pos.x + r, pos.y)
                diamond.lineTo(pos.x, pos.y + r)
                diamond.lineTo(pos.x - r, pos.y)
                diamond.close()
                drawPath(path = diamond, color = baseColor)
                drawPath(path = diamond, color = Color.White.copy(alpha = 0.55f), style = diamondOutline)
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
internal fun StarMapNodeInspectorSheet(
    profile: String,
    node: StarMapNode,
    graph: StarMapGraph,
    readOnlyPreview: Boolean,
    client: MemoryEditorClient,
    onFocusNode: (String) -> Unit,
    onAccessDenied: (String) -> Unit,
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
    var needsReload by remember(node.id) { mutableStateOf(false) }
    var preserveDraftOnReload by remember(node.id) { mutableStateOf(false) }
    var loading by remember(node.id) { mutableStateOf(!readOnlyPreview) }
    var busy by remember(node.id) { mutableStateOf(false) }
    var error by remember(node.id) { mutableStateOf<String?>(null) }

    var retry by remember(node.id) { mutableStateOf(false) }

    fun reportFailure(
        err: Exception,
        fallback: String,
    ) {
        if (err is ApiException && (err.httpCode == 401 || err.httpCode == 403)) {
            onAccessDenied(err.message ?: "当前无法访问记忆星图")
        } else {
            error = err.message ?: fallback
        }
    }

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

    LaunchedEffect(node.id, profile, readOnlyPreview, retry) {
        if (readOnlyPreview) return@LaunchedEffect
        loading = true
        error = null
        try {
            val loaded = client.getLearningNode(profile, node.id, node.kind)
            check(loaded.ok && loaded.id == node.id && loaded.kind == node.kind) { "无法读取节点正文" }
            detail = loaded
            draftContent = loaded.content
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            reportFailure(err, "无法读取节点正文")
        } finally {
            loading = false
        }
    }

    val sheetScheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        containerColor = sheetScheme.surfaceContainerHigh,
        contentColor = sheetScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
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
                SettingsNoticeCard("导入的布局预览不包含正文内容，也不支持编辑或删除。")
            } else if (loading) {
                HermesShimmerList(count = 3, lines = 2)
            } else if (needsReload) {
                if (preserveDraftOnReload && draftContent.isNotBlank()) {
                    OutlinedTextField(
                        value = draftContent,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("待核对的草稿（只读，可复制）") },
                        textStyle = HermesCodeTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                        minLines = 4,
                        maxLines = 10,
                        modifier = Modifier.fillMaxWidth().testTag("star-map-node-draft"),
                    )
                }
                HermesButton(
                    text = "重新加载核对",
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onMutated,
                )
            } else if (detail == null) {
                HermesButton("重新读取节点", onClick = { retry = !retry })
            } else if (editing) {
                OutlinedTextField(
                    value = draftContent,
                    onValueChange = { draftContent = it },
                    label = { Text(if (node.kind == StarMapNodeKind.SKILL) "编辑 SKILL.md" else "编辑记忆条目") },
                    textStyle = HermesCodeTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    minLines = 6,
                    maxLines = 14,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("star-map-node-draft"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    HermesButton("取消", style = HermesButtonStyle.Text, enabled = !busy, onClick = { editing = false })
                    Spacer(Modifier.width(8.dp))
                    HermesButton(
                        text = if (busy) "保存中…" else "保存更改",
                        enabled = !busy && !needsReload && draftContent.isNotBlank(),
                        onClick = save@{
                            if (busy || needsReload || !editing || detail == null || draftContent.isBlank()) return@save
                            val draft = draftContent
                            busy = true
                            scope.launch {
                                error = null
                                try {
                                    val result = client.updateLearningNode(profile, node.id, draft)
                                    check(result.ok) { result.message.ifBlank { "保存失败" } }
                                    onMutated()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    if (isUncertainMemoryNodeMutationError(err)) {
                                        needsReload = true
                                        preserveDraftOnReload = true
                                        editing = false
                                        error =
                                            err.message?.takeIf(String::isNotBlank)
                                                ?: "未能确认保存结果，请勿重复提交；可先复制草稿，再重新加载核对。"
                                    } else {
                                        reportFailure(err, "保存失败")
                                    }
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
                        enabled = !busy && !needsReload,
                        modifier = Modifier.weight(1f),
                        onClick = { if (!needsReload) editing = true },
                    )
                    HermesButton(
                        text = if (node.kind == StarMapNodeKind.SKILL) "归档技能" else "删除记忆",
                        leadingIcon = if (node.kind == StarMapNodeKind.SKILL) AppIconName.Archive else AppIconName.Trash,
                        style = HermesButtonStyle.Danger,
                        enabled = !busy && !needsReload,
                        modifier = Modifier.weight(1f),
                        onClick = { if (!needsReload) confirmDelete = true },
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        val isSkill = node.kind == StarMapNodeKind.SKILL
        SettingsConfirmDialog(
            title = if (isSkill) "归档技能 ${node.label}？" else "永久删除该记忆条目？",
            impact =
                if (isSkill) {
                    "归档后该技能不会自动加载，随时可在技能养护中恢复。已固定技能需先取消固定。"
                } else {
                    "将从 $profile 的 ${node.memorySource.fileName.ifBlank { "记忆" }} 永久移除「${node.label}」，无法撤销。"
                },
            confirmLabel = if (isSkill) "确认归档" else "确认永久删除",
            destructive = true,
            confirmEnabled = !busy && !needsReload,
            onDismiss = { if (!busy) confirmDelete = false },
            onConfirm = delete@{
                if (busy || needsReload || !confirmDelete || detail == null || readOnlyPreview) return@delete
                busy = true
                scope.launch {
                    error = null
                    try {
                        val result = client.deleteLearningNode(profile, node.id)
                        check(result.ok) { result.message.ifBlank { "操作失败" } }
                        confirmDelete = false
                        onMutated()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        confirmDelete = false
                        if (isUncertainMemoryNodeMutationError(err)) {
                            needsReload = true
                            error =
                                err.message?.takeIf(String::isNotBlank)
                                    ?: "未能确认操作结果，请勿重复提交，请重新加载核对。"
                        } else {
                            reportFailure(err, "操作失败")
                        }
                    } finally {
                        busy = false
                    }
                }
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
    graph: StarMapGraph?,
    onImportPreview: (PreparedStarMap) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // A late server response must not switch away from a pasted code.
    var sharing by remember { mutableStateOf(graph != null) }
    val tab = if (sharing && graph != null) 0 else 1
    var shareCode by remember(graph) { mutableStateOf<String?>(null) }
    var shareError by remember(graph) { mutableStateOf<String?>(null) }
    var importText by remember { mutableStateOf("") }
    var importError by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tab, graph) {
        if (graph == null || tab != 0 || shareCode != null) return@LaunchedEffect
        try {
            shareCode = withContext(Dispatchers.Default) { StarMapShareCodec.encodeForSharing(graph) }
        } catch (stop: CancellationException) {
            throw stop
        } catch (err: StarMapShareCodeException) {
            shareError = err.message ?: "无法生成布局码，请检查星图大小。"
        } catch (_: Exception) {
            shareError = "无法生成布局码，请检查星图大小。"
        }
    }
    LaunchedEffect(pending, tab) {
        val code = pending ?: return@LaunchedEffect
        if (tab != 1) return@LaunchedEffect
        try {
            val decoded = withContext(Dispatchers.Default) { StarMapShareCodec.decode(code) }
            val prepared = prepareStarMap(decoded)
            if (pending == code && tab == 1) onImportPreview(prepared)
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: Exception) {
            importError = "无法读取布局码，请检查内容是否完整。"
        } finally {
            if (pending == code) pending = null
        }
    }

    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("分享星图布局", style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (graph == null) {
                    Text("当前没有可分享的布局。你仍可粘贴布局码，在本机预览。")
                } else {
                    HermesSegmentedControl(
                        options = listOf("分享布局码", "导入预览"),
                        selectedIndex = tab,
                        onSelect = {
                            if (it != tab) pending = null
                            sharing = it == 0
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (tab == 0) {
                    SettingsNoticeCard(
                        text = "记忆标题已替换为编号，不包含个人记忆正文。技能名称、分类、时间、使用情况和连线仍可见。",
                        tone = HermesBadgeTone.Success,
                    )
                    shareError?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                    val encoded = shareCode
                    if (encoded != null) {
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
                            Text(encoded.take(4096), style = HermesCodeTextStyle)
                        }
                        if (encoded.length > 4096) {
                            Text("这里只预览开头，复制和分享使用完整布局码（共 ${encoded.length} 个字符）。")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HermesButton(
                                text = "复制布局码",
                                leadingIcon = AppIconName.Copy,
                                style = HermesButtonStyle.Tonal,
                                modifier = Modifier.weight(1f),
                                onClick = { copyTextWithToast(context, "Hermes 星图布局码", encoded, "已复制布局码") },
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
                                    try {
                                        context.startActivity(Intent.createChooser(intent, "分享星图布局"))
                                    } catch (_: Exception) {
                                        shareError = "无法打开系统分享，可尝试复制布局码。"
                                    }
                                },
                            )
                        }
                    } else if (shareError == null) {
                        Text("正在生成布局码…")
                    }
                } else {
                    importError?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                    OutlinedTextField(
                        value = importText,
                        enabled = pending == null,
                        onValueChange = {
                            importText = it
                            importError = null
                        },
                        label = { Text("粘贴布局分享码") },
                        modifier = Modifier.fillMaxWidth().testTag("star-map-import"),
                        placeholder = { Text("粘贴分享码") },
                        minLines = 3,
                        maxLines = 6,
                    )
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        confirmButton = {
            if (tab == 1) {
                TextButton(
                    enabled = importText.isNotBlank() && pending == null,
                    onClick = {
                        if (pending == null) {
                            importError = null
                            pending = importText
                        }
                    },
                ) { Text(if (pending == null) "解析预览" else "正在解析…") }
            }
        },
    )
}

internal fun privateStarMapClip(text: String): ClipData =
    ClipData.newPlainText("Hermes 星图数据", text).apply {
        description.extras =
            PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
    }

@Composable
internal fun StarMapRawExportDialog(
    label: String,
    graph: StarMapGraph,
    onDismiss: () -> Unit,
    writeClip: ((ClipData) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmed by remember(graph) { mutableStateOf(false) }
    var copying by remember(graph) { mutableStateOf(false) }
    var failed by remember(graph) { mutableStateOf(false) }

    SettingsConfirmDialog(
        title = "导出原始星图与记忆数据",
        confirmLabel = if (copying) "正在准备…" else "复制 JSON",
        destructive = true,
        confirmEnabled = confirmed && !copying,
        onDismiss = onDismiss,
        onConfirm = copy@{
            if (!confirmed || copying) return@copy
            copying = true
            failed = false
            scope.launch {
                try {
                    val raw = withContext(Dispatchers.Default) { formatRawStarMapExportJson(graph) }
                    val clip = privateStarMapClip(raw)
                    if (writeClip == null) {
                        checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
                    } else {
                        writeClip(clip)
                    }
                    onDismiss()
                } catch (stop: CancellationException) {
                    throw stop
                } catch (_: Exception) {
                    failed = true
                } finally {
                    copying = false
                }
            }
        },
        body = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsNoticeCard(
                    text =
                        "将把「$label」的星图和 ${graph.memory.size} 条记忆卡片复制到系统剪贴板。" +
                            "卡片含私人原文，长记忆可能被截短，不能用作完整备份。请勿公开分享。",
                    tone = HermesBadgeTone.Danger,
                )
                if (failed) {
                    SettingsNoticeCard("未能复制星图数据。请检查剪贴板或数据大小。", tone = HermesBadgeTone.Danger)
                }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = confirmed,
                                enabled = !copying,
                                role = Role.Checkbox,
                                onValueChange = { confirmed = it },
                            ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = confirmed, onCheckedChange = null, enabled = !copying)
                    Text("我确认将这些私人数据复制到剪贴板", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
    )
}

internal fun formatStarMapEpochDate(rawEpoch: Long): String {
    if (rawEpoch <= 0L) return "全部时间"
    val millis = if (rawEpoch > 10_000_000_000L) rawEpoch else rawEpoch * 1000L
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(millis))
}
