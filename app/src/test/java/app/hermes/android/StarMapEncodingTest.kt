package app.hermes.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StarMapEncodingTest {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun rejected(graph: StarMapGraph) {
        val error = runCatching { StarMapShareCodec.encodeForSharing(graph) }.exceptionOrNull()
        assertTrue(error is StarMapShareCodeException)
    }

    @Test
    fun mixedUnalignedFieldsPreserveTheV3BitOrderAndZeroPadding() {
        val writer = StarMapShareCodec.BitWriter()
        writer.bit(true)
        writer.uint(5, 3)
        writer.varint(128)
        writer.uint(0x1a5, 9)
        val prefix = writer.toByteArray()
        writer.str("星A")
        writer.bit(true)
        assertArrayEquals(bytes("1b20501a"), prefix)
        assertArrayEquals(bytes("1b20501ac11cf33328"), writer.toByteArray())
        assertArrayEquals(writer.toByteArray(), writer.toByteArray())
    }

    @Test
    fun twoNodeLayoutMatchesFixedV3BytesBeforeCompression() {
        val skill =
            StarMapNode(
                id = "a",
                label = "ab",
                kind = StarMapNodeKind.SKILL,
                category = "星",
                timestamp = 100L,
                useCount = 128,
                state = StarMapNodeState.DISABLED,
                createdBy = StarMapCreatedBy.LEARN,
                pinned = true,
            )
        val memory =
            StarMapNode(
                id = "b",
                label = "x",
                kind = StarMapNodeKind.MEMORY,
                category = "星",
                timestamp = 200L,
                useCount = 3,
                state = StarMapNodeState.ARCHIVED,
                memorySource = StarMapMemorySource.PROFILE,
                createdBy = StarMapCreatedBy.USER,
            )
        val graph = StarMapGraph(nodes = listOf(skill, memory), edges = listOf(StarMapEdge("b", "a")))
        val encoded = StarMapShareCodec.encode(graph)
        assertArrayEquals(
            bytes("c891020604616206e6989f02780400040204e40120818041eaff0b04"),
            StarMapShareCodec.decodeRawPayloadBytes(encoded),
        )
    }

    @Test
    fun textLimitCountsUtf8BytesInsteadOfCharacters() {
        val text = "星".repeat(21_845) + "!"
        val node = StarMapNode("s", "a", StarMapNodeKind.SKILL, category = text)
        val graph = StarMapGraph(nodes = listOf(node))
        val code = StarMapShareCodec.encodeForSharing(graph)
        val decoded = StarMapShareCodec.decode(code)
        assertEquals(text, decoded.nodes.single().category)
        rejected(graph.copy(nodes = listOf(node.copy(category = text + "x"))))
    }

    @Test
    fun decompressedLimitIncludesMetadataAndRejectsJustOneExtraByte() {
        // 32 distinct long categories, one empty label. 102 bytes of framing and
        // dictionary lengths plus 32 nodes of 33 bits each = 234 bytes of overhead.
        val nodes =
            List(32) { i ->
                val size = if (i == 31) 65_536 - 234 else 65_536
                val category = ('A' + i).toString().repeat(size)
                StarMapNode("s$i", "", StarMapNodeKind.SKILL, category = category)
            }
        val graph = StarMapGraph(nodes = nodes)
        val code = StarMapShareCodec.encodeForSharing(graph)
        assertEquals(2 * 1024 * 1024, StarMapShareCodec.decodeRawPayloadBytes(code).size)
        val decoded = StarMapShareCodec.decode(code)
        assertEquals(nodes.last().category, decoded.nodes.last().category)
        rejected(graph.copy(nodes = nodes.dropLast(1) + nodes.last().copy(category = nodes.last().category + "!")))
    }

    @Test
    fun fullNodeDictionaryAndEdgeLimitsRoundTripWithoutTruncation() {
        val nodes = List(50_000) { StarMapNode("s$it", "n$it", StarMapNodeKind.SKILL, category = "c$it") }
        val edge = StarMapEdge(nodes.last().id, nodes.first().id)
        val edges = List(200_000) { edge }
        val graph = StarMapGraph(nodes = nodes, edges = edges)
        val decoded = StarMapShareCodec.decode(StarMapShareCodec.encodeForSharing(graph))
        assertEquals(nodes, decoded.nodes)
        assertEquals(edges, decoded.edges)
        rejected(graph.copy(nodes = nodes + StarMapNode("extra", "extra", StarMapNodeKind.SKILL)))
        rejected(graph.copy(edges = edges + edge))
    }
}
