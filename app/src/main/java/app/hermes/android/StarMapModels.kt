package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class StarMapNodeKind(
    val wireValue: String,
    val label: String,
) {
    SKILL("skill", "技能"),
    MEMORY("memory", "记忆"),
    ;

    companion object {
        fun fromWire(raw: String?): StarMapNodeKind =
            when (raw?.trim()?.lowercase()) {
                "memory" -> MEMORY
                else -> SKILL
            }
    }
}

internal enum class StarMapNodeState(
    val wireValue: String,
    val label: String,
) {
    ACTIVE("active", "活跃"),
    ARCHIVED("archived", "已归档"),
    DISABLED("disabled", "已停用"),
    DRAFT("draft", "草稿"),
    ;

    companion object {
        fun fromWire(raw: String?): StarMapNodeState =
            when (raw?.trim()?.lowercase()) {
                "archived" -> ARCHIVED
                "disabled" -> DISABLED
                "draft" -> DRAFT
                else -> ACTIVE
            }
    }
}

internal enum class StarMapMemorySource(
    val wireValue: String,
    val fileName: String,
) {
    NONE("none", ""),
    MEMORY("memory", "MEMORY.md"),
    PROFILE("profile", "USER.md"),
    ;

    companion object {
        fun fromWire(raw: String?): StarMapMemorySource =
            when (raw?.trim()?.lowercase()) {
                "memory" -> MEMORY
                "profile", "user" -> PROFILE
                else -> NONE
            }
    }
}

internal enum class StarMapCreatedBy(
    val wireValue: String,
    val label: String,
) {
    NONE("none", "未标记"),
    AGENT("agent", "Agent 创建"),
    USER("user", "用户创建"),
    LEARN("learn", "学习提炼"),
    ;

    companion object {
        fun fromWire(raw: String?): StarMapCreatedBy =
            when (raw?.trim()?.lowercase()) {
                "agent" -> AGENT
                "user" -> USER
                "learn" -> LEARN
                else -> NONE
            }
    }
}

@Immutable
internal data class StarMapNode(
    val id: String,
    val label: String,
    val kind: StarMapNodeKind,
    val category: String = "",
    val timestamp: Long? = null,
    val useCount: Int = 0,
    val state: StarMapNodeState = StarMapNodeState.ACTIVE,
    val createdBy: StarMapCreatedBy = StarMapCreatedBy.NONE,
    val memorySource: StarMapMemorySource = StarMapMemorySource.NONE,
    val pinned: Boolean = false,
    val linkedSessionId: String? = null,
)

@Immutable
internal data class StarMapEdge(
    val source: String,
    val target: String,
)

@Immutable
internal data class StarMapCluster(
    val category: String,
    val count: Int,
)

/**
 * Full personal memory card from `GET /api/learning/graph`.
 * Strictly excluded from HML v3 share codes; included only in explicit user-confirmed raw export.
 */
@Immutable
internal data class StarMapMemoryCard(
    val source: StarMapMemorySource,
    val timestamp: Long?,
    val title: String,
    val body: String,
    val fingerprint: String = "",
)

@Immutable
internal data class StarMapStats(
    val nodes: Int = 0,
    val relatedEdges: Int = 0,
    val edgesPerNode: Double = 0.0,
    val linkedNodes: Int = 0,
    val isolatedPct: Double = 0.0,
    val categories: Int = 0,
    val agentCreated: Int = 0,
    val used: Int = 0,
    val memoryNodes: Int = 0,
    val memorySkillEdges: Int = 0,
    val learnedSkills: Int = 0,
    val imported: Boolean = false,
)

@Immutable
internal data class StarMapGraph(
    val nodes: List<StarMapNode> = emptyList(),
    val edges: List<StarMapEdge> = emptyList(),
    val clusters: List<StarMapCluster> = emptyList(),
    val memory: List<StarMapMemoryCard> = emptyList(),
    val stats: StarMapStats = StarMapStats(),
)

@Immutable
internal data class StarMapNodeDetail(
    val ok: Boolean,
    val kind: StarMapNodeKind,
    val id: String,
    val label: String,
    val content: String,
    val linkedSessionId: String? = null,
)

@Immutable
internal data class StarMapNodeMutationResult(
    val ok: Boolean,
    val message: String,
)

@Immutable
internal data class StarMapFilter(
    val kind: StarMapNodeKind? = null,
    val category: String? = null,
    val state: StarMapNodeState? = null,
    val query: String = "",
    val timelineProgress: Float = 1f,
)

@Immutable
internal data class StarMapPoint(
    val x: Float,
    val y: Float,
    val radius: Float,
    val recency: Float,
)

@Immutable
internal data class StarMapRing(
    val radius: Float,
    val timestamp: Long?,
    val ratio: Float,
)

@Immutable
internal data class StarMapLayout(
    val positions: Map<String, StarMapPoint>,
    val rings: List<StarMapRing>,
    val minTimestamp: Long,
    val maxTimestamp: Long,
    val maxRadius: Float,
)

internal fun parseStarMapGraph(json: JSONObject): StarMapGraph {
    val nodesArr = json.optJSONArray("nodes") ?: JSONArray()
    val nodes =
        buildList {
            for (i in 0 until nodesArr.length()) {
                val row = nodesArr.optJSONObject(i) ?: continue
                val id = (row.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val kind = StarMapNodeKind.fromWire(row.opt("kind") as? String)
                val label = (row.opt("label") as? String)?.trim().orEmpty().ifBlank { id }
                val category = (row.opt("category") as? String)?.trim().orEmpty()
                val timestamp = starMapOptionalTimestamp(row.opt("timestamp"))
                val useCount = starMapNonNegInt(row.opt("useCount") ?: row.opt("use_count"))
                val state = StarMapNodeState.fromWire(row.opt("state") as? String)
                val createdBy = StarMapCreatedBy.fromWire((row.opt("createdBy") ?: row.opt("created_by")) as? String)
                val memSource =
                    if (kind == StarMapNodeKind.MEMORY) {
                        val parsed = StarMapMemorySource.fromWire((row.opt("memorySource") ?: row.opt("memory_source")) as? String)
                        if (parsed == StarMapMemorySource.NONE) StarMapMemorySource.MEMORY else parsed
                    } else {
                        StarMapMemorySource.NONE
                    }
                val pinned = row.opt("pinned") == true
                val sessionId =
                    ((row.opt("session_id") ?: row.opt("sessionId") ?: row.opt("linked_session_id")) as? String)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                add(
                    StarMapNode(
                        id = id,
                        label = label,
                        kind = kind,
                        category = category,
                        timestamp = timestamp,
                        useCount = useCount,
                        state = state,
                        createdBy = createdBy,
                        memorySource = memSource,
                        pinned = pinned,
                        linkedSessionId = sessionId,
                    ),
                )
            }
        }

    val nodeIds = nodes.mapTo(HashSet()) { it.id }
    val edgesArr = json.optJSONArray("edges") ?: JSONArray()
    val edges =
        buildList {
            for (i in 0 until edgesArr.length()) {
                val row = edgesArr.optJSONObject(i) ?: continue
                val src = (row.opt("source") as? String)?.trim().orEmpty()
                val dst = (row.opt("target") as? String)?.trim().orEmpty()
                if (src.isNotEmpty() && dst.isNotEmpty() && src in nodeIds && dst in nodeIds) {
                    add(StarMapEdge(src, dst))
                }
            }
        }

    val clustersArr = json.optJSONArray("clusters")
    val clusters =
        if (clustersArr != null) {
            buildList {
                for (i in 0 until clustersArr.length()) {
                    val row = clustersArr.optJSONObject(i) ?: continue
                    val category = (row.opt("category") as? String)?.trim().orEmpty()
                    val count = starMapNonNegInt(row.opt("count"))
                    add(StarMapCluster(category = category, count = count))
                }
            }
        } else {
            rebuildStarMapClusters(nodes)
        }

    val memoryArr = json.optJSONArray("memory") ?: JSONArray()
    val memory =
        buildList {
            for (i in 0 until memoryArr.length()) {
                val row = memoryArr.optJSONObject(i) ?: continue
                val source =
                    StarMapMemorySource.fromWire(row.opt("source") as? String).let {
                        if (it == StarMapMemorySource.NONE) StarMapMemorySource.MEMORY else it
                    }
                val title = (row.opt("title") as? String)?.trim().orEmpty()
                val body = (row.opt("body") as? String).orEmpty()
                val fingerprint = (row.opt("fingerprint") as? String)?.trim().orEmpty()
                add(
                    StarMapMemoryCard(
                        source = source,
                        timestamp = starMapOptionalTimestamp(row.opt("timestamp")),
                        title = title,
                        body = body,
                        fingerprint = fingerprint,
                    ),
                )
            }
        }

    val statsObj = json.optJSONObject("stats")
    val stats =
        StarMapStats(
            nodes = starMapNonNegInt(statsObj?.opt("nodes")).let { if (it == 0) nodes.size else it },
            relatedEdges = starMapNonNegInt(statsObj?.opt("related_edges")),
            edgesPerNode = starMapNonNegDouble(statsObj?.opt("edges_per_node")),
            linkedNodes = starMapNonNegInt(statsObj?.opt("linked_nodes")),
            isolatedPct = starMapNonNegDouble(statsObj?.opt("isolated_pct")),
            categories = starMapNonNegInt(statsObj?.opt("categories")).let { if (it == 0) clusters.size else it },
            agentCreated = starMapNonNegInt(statsObj?.opt("agent_created")),
            used = starMapNonNegInt(statsObj?.opt("used")),
            memoryNodes = starMapNonNegInt(statsObj?.opt("memory_nodes")).let { if (it == 0) memory.size else it },
            memorySkillEdges = starMapNonNegInt(statsObj?.opt("memory_skill_edges")),
            learnedSkills = starMapNonNegInt(statsObj?.opt("learned_skills")),
            imported = statsObj?.opt("imported") == true,
        )

    return StarMapGraph(
        nodes = nodes,
        edges = edges,
        clusters = clusters,
        memory = memory,
        stats = stats,
    )
}

internal fun rebuildStarMapClusters(nodes: List<StarMapNode>): List<StarMapCluster> =
    nodes
        .groupingBy { it.category }
        .eachCount()
        .entries
        .map { (cat, count) -> StarMapCluster(category = cat, count = count) }
        .sortedByDescending { it.count }

internal fun starMapTimestampBounds(nodes: List<StarMapNode>): Pair<Long, Long> {
    var minTs = Long.MAX_VALUE
    var maxTs = Long.MIN_VALUE
    for (node in nodes) {
        val ts = node.timestamp ?: continue
        if (ts < minTs) minTs = ts
        if (ts > maxTs) maxTs = ts
    }
    return if (minTs == Long.MAX_VALUE) 0L to 0L else minTs to maxTs
}

internal fun starMapTimelineCutoff(
    minTs: Long,
    maxTs: Long,
    progress: Float,
): Long {
    if (maxTs <= minTs || progress >= 1f || !progress.isFinite()) return maxTs
    if (progress <= 0f) return minTs
    return minTs + ((maxTs - minTs).toDouble() * progress.toDouble()).toLong()
}

internal fun StarMapFilter.forRefreshedGraph(graph: StarMapGraph): StarMapFilter {
    val (start, end) = starMapTimestampBounds(graph.nodes)
    return copy(
        category = category?.takeIf { selected -> graph.clusters.size > 1 && graph.clusters.any { it.category == selected } },
        timelineProgress = if (start == end) 1f else timelineProgress,
    )
}

internal fun filterStarMapGraph(
    graph: StarMapGraph,
    filter: StarMapFilter,
): StarMapGraph {
    val (minTs, maxTs) = starMapTimestampBounds(graph.nodes)
    val cutoffTs = starMapTimelineCutoff(minTs, maxTs, filter.timelineProgress)
    val needle = filter.query.trim()
    val visibleNodes =
        graph.nodes.filter { node ->
            val kindOk = filter.kind == null || node.kind == filter.kind
            val categoryOk = filter.category == null || node.category == filter.category
            val stateOk = filter.state == null || node.state == filter.state
            val queryOk =
                needle.isEmpty() ||
                    node.label.contains(needle, ignoreCase = true) ||
                    node.category.contains(needle, ignoreCase = true) ||
                    node.id.contains(needle, ignoreCase = true)
            val timeOk = node.timestamp == null || node.timestamp <= cutoffTs
            kindOk && categoryOk && stateOk && queryOk && timeOk
        }
    val visibleIds = visibleNodes.mapTo(HashSet()) { it.id }
    val visibleEdges = graph.edges.filter { it.source in visibleIds && it.target in visibleIds }
    return graph.copy(
        nodes = visibleNodes,
        edges = visibleEdges,
        clusters = rebuildStarMapClusters(visibleNodes),
    )
}

/**
 * Deterministic radial time-axis layout with category sector grouping and gentle collision relaxation.
 * Keeps oldest nodes near the inner rings and newest nodes toward the outer rings, matching the
 * chronological growth replay scrubber.
 */
internal fun computeStarMapLayout(
    graph: StarMapGraph,
    canvasRadius: Float = 360f,
): StarMapLayout = computeStarMapLayout(graph, canvasRadius) {}

internal fun computeStarMapLayout(
    graph: StarMapGraph,
    canvasRadius: Float = 360f,
    checkActive: () -> Unit,
): StarMapLayout {
    checkActive()
    val (minTs, maxTs) = starMapTimestampBounds(graph.nodes)
    val span = max(0L, maxTs - minTs)
    val rings =
        listOf(0.28f, 0.52f, 0.76f, 0.96f).map { ratio ->
            val ts = if (minTs > 0L) minTs + (span * ratio).toLong() else null
            StarMapRing(radius = canvasRadius * ratio, timestamp = ts, ratio = ratio)
        }
    if (graph.nodes.isEmpty()) {
        return StarMapLayout(emptyMap(), rings, minTs, maxTs, canvasRadius)
    }

    val categories =
        graph.nodes
            .map { it.category }
            .distinct()
            .sorted()
    val sectorByCategory = categories.withIndex().associate { it.value to it.index }
    val sectorSpan = (2.0 * PI) / max(1, categories.size)
    val byCategoryOrder = mutableMapOf<String, Int>()
    val countByCategory = graph.nodes.groupingBy { it.category }.eachCount()

    data class MutablePoint(
        val id: String,
        var x: Float,
        var y: Float,
        val targetRadius: Float,
        val radius: Float,
        val recency: Float,
    )

    val working =
        graph.nodes.mapIndexed { index, node ->
            val recency =
                when {
                    node.timestamp == null -> 0.45f
                    span <= 0L -> 0.55f
                    else -> ((node.timestamp - minTs).toDouble() / span.toDouble()).toFloat().coerceIn(0f, 1f)
                }
            val targetRadius = canvasRadius * (0.18f + 0.76f * recency)
            val sector = sectorByCategory[node.category] ?: 0
            val idxInSector = byCategoryOrder[node.category] ?: 0
            byCategoryOrder[node.category] = idxInSector + 1
            val totalInSector = max(1, countByCategory[node.category] ?: 1)
            val localOffset =
                if (totalInSector == 1) {
                    0.5
                } else {
                    0.12 + 0.76 * (idxInSector.toDouble() / (totalInSector - 1).toDouble())
                }
            val jitter = ((index * 2654435761L ushr 24) and 0xFFL).toDouble() / 255.0
            val angle = sector * sectorSpan + localOffset * sectorSpan + (jitter - 0.5) * 0.08
            val visualRadius =
                when (node.kind) {
                    StarMapNodeKind.MEMORY -> 10f
                    StarMapNodeKind.SKILL ->
                        (10f + min(14f, sqrt(node.useCount.toFloat().coerceAtLeast(0f)) * 3.2f) + if (node.pinned) 2.5f else 0f)
                }
            MutablePoint(
                id = node.id,
                x = (cos(angle) * targetRadius).toFloat(),
                y = (sin(angle) * targetRadius).toFloat(),
                targetRadius = targetRadius,
                radius = visualRadius,
                recency = recency,
            )
        }

    // Resolve links once. All edges still contribute to the layout in every pass.
    val indexById = working.withIndex().associate { it.value.id to it.index }
    val ends = IntArray(graph.edges.size * 2)
    var endCount = 0
    for (edge in graph.edges) {
        val from = indexById[edge.source] ?: continue
        val to = indexById[edge.target] ?: continue
        ends[endCount++] = from
        ends[endCount++] = to
    }

    val dense = working.size > 160
    val spacing = if (dense) sqrt(640f / working.size).coerceIn(0.15f, 1f) else 1f

    fun separate(
        a: MutablePoint,
        b: MutablePoint,
    ) {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val minDist = (a.radius + b.radius + 14f) * spacing
        val squared = dx * dx + dy * dy
        if (squared >= minDist * minDist) return
        val dist = (if (dense) sqrt(squared) else hypot(dx, dy)).coerceAtLeast(0.01f)
        val push = (minDist - dist) * 0.35f
        val nx = dx / dist
        val ny = dy / dist
        a.x -= nx * push
        a.y -= ny * push
        b.x += nx * push
        b.y += ny * push
    }

    // A cell is at least one collision diameter across. The one-cell border lets
    // us visit all nine neighbouring buckets without checking bounds per pair.
    val extent = canvasRadius * 1.02f
    val cell = max((2f * working.maxOf { it.radius } + 14f) * spacing, extent / 64f)
    val side = (2f * extent / cell).toInt().coerceIn(0, 128) + 3
    val heads = if (dense) IntArray(side * side) else IntArray(0)
    val next = if (dense) IntArray(working.size) else IntArray(0)
    val iterations = if (dense) 12 else 28
    repeat(iterations) { pass ->
        checkActive()
        if (!dense) {
            for (i in working.indices) {
                for (j in i + 1 until working.size) separate(working[i], working[j])
            }
        } else {
            heads.fill(-1)
            // Co-timed nodes can fall into a single cell. Bound the local sample
            // and alternate traversal so dense buckets never become all-pairs.
            val start = working.size * pass / iterations
            for (step in working.indices) {
                if (step % 1024 == 0) checkActive()
                val i = if (pass % 2 == 0) (start + step) % working.size else (start + working.size - step) % working.size
                val point = working[i]
                val x = ((point.x + extent) / cell).toInt().coerceIn(0, side - 3) + 1
                val y = ((point.y + extent) / cell).toInt().coerceIn(0, side - 3) + 1
                val bucket = y * side + x
                for (row in y - 1..y + 1) {
                    val mid = row * side + x
                    for (slot in mid - 1..mid + 1) {
                        var j = heads[slot]
                        var sampled = 0
                        while (j >= 0 && sampled < 6) {
                            separate(point, working[j])
                            j = next[j]
                            sampled++
                        }
                    }
                }
                next[i] = heads[bucket]
                heads[bucket] = i
            }
        }
        for (i in 0 until endCount step 2) {
            if (i % 8192 == 0) checkActive()
            val ai = ends[i]
            val bi = ends[i + 1]
            val a = working[ai]
            val b = working[bi]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val dist = hypot(dx, dy).coerceAtLeast(0.01f)
            val desired = 72f
            if (dist > desired) {
                val pull = (dist - desired) * 0.015f
                val nx = dx / dist
                val ny = dy / dist
                a.x += nx * pull
                a.y += ny * pull
                b.x -= nx * pull
                b.y -= ny * pull
            }
        }
        for (pt in working) {
            val dist = hypot(pt.x, pt.y).coerceAtLeast(0.01f)
            val blended = dist + (pt.targetRadius - dist) * 0.22f
            val clamped = blended.coerceIn(canvasRadius * 0.12f, canvasRadius * 1.02f)
            pt.x = (pt.x / dist) * clamped
            pt.y = (pt.y / dist) * clamped
        }
    }

    val positions =
        working.associate { pt ->
            pt.id to StarMapPoint(x = pt.x, y = pt.y, radius = pt.radius, recency = pt.recency)
        }
    return StarMapLayout(
        positions = positions,
        rings = rings,
        minTimestamp = minTs,
        maxTimestamp = maxTs,
        maxRadius = canvasRadius,
    )
}

/**
 * Raw JSON includes the personal text provided in memory cards. The service may truncate long entries.
 * Must NEVER be triggered by "Share Layout (HML v3)"; requires explicit user confirmation.
 */
internal fun formatRawStarMapExportJson(graph: StarMapGraph): String {
    val root = JSONObject()
    root.put("format", "hermes-starmap-raw-v1")
    root.put("includes_personal_memory_prose", true)
    root.put("memory_cards_may_be_truncated", true)
    root.put(
        "nodes",
        JSONArray().apply {
            graph.nodes.forEach { n ->
                put(
                    JSONObject()
                        .put("id", n.id)
                        .put("label", n.label)
                        .put("kind", n.kind.wireValue)
                        .put("category", n.category)
                        .put("timestamp", n.timestamp ?: JSONObject.NULL)
                        .put("useCount", n.useCount)
                        .put("state", n.state.wireValue)
                        .put("createdBy", if (n.createdBy == StarMapCreatedBy.NONE) JSONObject.NULL else n.createdBy.wireValue)
                        .put("memorySource", if (n.memorySource == StarMapMemorySource.NONE) JSONObject.NULL else n.memorySource.wireValue)
                        .put("pinned", n.pinned),
                )
            }
        },
    )
    root.put(
        "edges",
        JSONArray().apply {
            graph.edges.forEach { e ->
                put(JSONObject().put("source", e.source).put("target", e.target))
            }
        },
    )
    root.put(
        "memory",
        JSONArray().apply {
            graph.memory.forEach { card ->
                put(
                    JSONObject()
                        .put("source", card.source.wireValue)
                        .put("timestamp", card.timestamp ?: JSONObject.NULL)
                        .put("title", card.title)
                        .put("body", card.body)
                        .put("fingerprint", card.fingerprint),
                )
            }
        },
    )
    return root.toString(2)
}

private fun starMapOptionalTimestamp(raw: Any?): Long? {
    val parsed =
        when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is Double -> if (raw.isFinite()) raw.toLong() else null
            is Number -> raw.toLong()
            else -> null
        }
    return parsed?.takeIf { it >= 0L }
}

private fun starMapNonNegInt(raw: Any?): Int =
    when (raw) {
        is Int -> raw.coerceAtLeast(0)
        is Long -> raw.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        is Double -> if (raw.isFinite() && raw >= 0.0) raw.toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
        else -> 0
    }

private fun starMapNonNegDouble(raw: Any?): Double =
    when (raw) {
        is Double -> if (raw.isFinite() && raw >= 0.0) raw else 0.0
        is Number -> raw.toDouble().takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        else -> 0.0
    }
