package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.math.hypot

class StarMapLayoutScaleTest {
    private fun graph(count: Int): StarMapGraph {
        val nodes =
            List(count) { index ->
                StarMapNode(
                    id = "n$index",
                    label = "Node $index",
                    kind = if (index % 2 == 0) StarMapNodeKind.MEMORY else StarMapNodeKind.SKILL,
                    timestamp = 100L,
                    category = "one",
                    pinned = true,
                    useCount = 50,
                )
            }
        return StarMapGraph(nodes = nodes, edges = nodes.zipWithNext { a, b -> StarMapEdge(a.id, b.id) })
    }

    @Test
    fun denseSingleRingAtTheImportLimitRetainsEveryNodeAndStaysInsideTheCanvas() {
        val input = graph(50_000)
        val layout = computeStarMapLayout(input)
        assertEquals(input.nodes.size, layout.positions.size)
        for (node in input.nodes) {
            val pt = layout.positions.getValue(node.id)
            assertTrue(hypot(pt.x, pt.y) in 43.19f..367.21f)
            assertTrue(pt.radius > 0f)
        }
        assertEquals(100L, layout.minTimestamp)
        assertEquals(layout.minTimestamp, layout.maxTimestamp)
    }

    @Test
    fun layoutIsRepeatableAcrossTheDenseThresholdAndSkipsDanglingLinks() {
        for (size in listOf(1, 160, 161, 4096)) {
            val graph = graph(size)
            val extra = graph.copy(edges = graph.edges + StarMapEdge("n0", "missing"))
            val expected = computeStarMapLayout(graph, 225f)
            assertEquals(expected, computeStarMapLayout(graph, 225f))
            assertEquals(expected, computeStarMapLayout(extra, 225f))
        }
    }

    @Test
    fun abandonedGraphStopsDuringTheFirstRelaxationPass() {
        var checks = 0
        val stopped =
            runCatching {
                computeStarMapLayout(graph(4096)) {
                    if (++checks == 4) throw CancellationException()
                }
            }.exceptionOrNull()
        assertTrue(stopped is CancellationException)
        assertEquals(4, checks)
    }
}
