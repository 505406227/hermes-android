package app.hermes.android

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Error thrown when an HML v3 Star Map share code is invalid, unsupported, or corrupted.
 */
internal class StarMapShareCodeException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/**
 * Exact wire-compatible implementation of Hermes Desktop's `HML` v3 Star Map Share Codec
 * (`apps/desktop/src/app/starmap/share-code.ts` + `apps/desktop/src/lib/loadout.ts`):
 * - Layout-only metadata (`kind`, 12-bit quantized relative time within `[minTs, maxTs]`,
 *   `useCount`, `state`, `memorySource`, `createdBy`, `pinned`, `<=64`-char trimmed label,
 *   category, and fixed-width node-index edges).
 * - **Personal memory prose (`graph.memory`) is strictly omitted and never serialized.**
 * - Framing: `HML` prefix + base64url(no-pad) of `[8-bit version=3 | 16-bit LE FNV-1a checksum | raw DEFLATE body]`.
 */
internal object StarMapShareCodec {
    internal const val PREFIX = "HML"
    internal const val VERSION = 3
    internal const val MAX_LABEL_LENGTH = 64

    private const val HEAD_BYTES = 3
    private const val REC_BITS = 12
    private const val REC_MAX = (1 shl REC_BITS) - 1 // 4095
    private const val MAX_DECOMPRESSED_BYTES = 2 * 1024 * 1024
    private const val MAX_DICT_ENTRIES = 100_000
    private const val MAX_NODES = 50_000
    private const val MAX_EDGES = 200_000
    private const val MAX_STRING_BYTES = 65_536

    private val kinds = listOf(StarMapNodeKind.SKILL, StarMapNodeKind.MEMORY)
    private val states =
        listOf(
            StarMapNodeState.ACTIVE,
            StarMapNodeState.ARCHIVED,
            StarMapNodeState.DISABLED,
            StarMapNodeState.DRAFT,
        )
    private val memorySources =
        listOf(
            StarMapMemorySource.NONE,
            StarMapMemorySource.MEMORY,
            StarMapMemorySource.PROFILE,
        )
    private val createdBys =
        listOf(
            StarMapCreatedBy.NONE,
            StarMapCreatedBy.AGENT,
            StarMapCreatedBy.USER,
            StarMapCreatedBy.LEARN,
        )

    private val whitespaceRegex = Regex("\\s+")
    private val base64UrlRegex = Regex("^[A-Za-z0-9_-]+$")

    /**
     * The service uses the first line of a memory for the node label. Remove it even
     * when the receiver supplied only nodes and no matching memory cards.
     */
    fun encodeForSharing(graph: StarMapGraph): String {
        checkNodeCount(graph)
        var ordinal = 0
        val nodes =
            graph.nodes.map { node ->
                if (node.kind == StarMapNodeKind.MEMORY ||
                    node.memorySource != StarMapMemorySource.NONE ||
                    node.id.startsWith("memory:", ignoreCase = true)
                ) {
                    ordinal++
                    node.copy(label = "记忆 $ordinal", category = "memory")
                } else {
                    node
                }
            }
        return encode(StarMapGraph(nodes = nodes, edges = graph.edges))
    }

    /** Wire codec preserves arbitrary labels. User-facing exports must use [encodeForSharing]. */
    fun encode(graph: StarMapGraph): String {
        checkNodeCount(graph)
        val bodyWriter = BitWriter()
        writeGraph(bodyWriter, graph)
        val rawBody = bodyWriter.toByteArray()
        val payload = deflateRaw(rawBody)
        val sum = checksum16(payload)

        val head = BitWriter()
        head.uint(VERSION, 8)
        head.uint(sum, 16)
        val headBytes = head.toByteArray()

        val framed = ByteArray(headBytes.size + payload.size)
        System.arraycopy(headBytes, 0, framed, 0, headBytes.size)
        System.arraycopy(payload, 0, framed, headBytes.size, payload.size)

        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(framed)
        return PREFIX + encoded
    }

    /**
     * Decodes an `HML` v3 share code back into a visualization-only [StarMapGraph]
     * with `memory = emptyList()` and `stats.imported = true`.
     */
    fun decode(code: String): StarMapGraph {
        val cleaned = code.replace(whitespaceRegex, "")
        val raw = if (cleaned.startsWith(PREFIX)) cleaned.removePrefix(PREFIX) else cleaned
        if (raw.isEmpty() || !base64UrlRegex.matches(raw)) {
            throw StarMapShareCodeException("That doesn't look like a map code.")
        }
        val framed =
            try {
                Base64.getUrlDecoder().decode(raw)
            } catch (error: IllegalArgumentException) {
                throw StarMapShareCodeException("That doesn't look like a map code.", error)
            }
        if (framed.size <= HEAD_BYTES) {
            throw StarMapShareCodeException("Map code is too short to be valid.")
        }
        val headReader = BitReader(framed.copyOfRange(0, HEAD_BYTES))
        val version = headReader.uint(8)
        val storedSum = headReader.uint(16)
        if (version != VERSION) {
            throw StarMapShareCodeException("Map code is version $version; this build reads version $VERSION.")
        }
        val payload = framed.copyOfRange(HEAD_BYTES, framed.size)
        if (checksum16(payload) != storedSum) {
            throw StarMapShareCodeException("Map code looks corrupted (checksum mismatch).")
        }
        val inflated =
            try {
                inflateRaw(payload)
            } catch (error: Exception) {
                throw StarMapShareCodeException("Map code is malformed: ${error.message ?: "inflate failed"}", error)
            }
        return try {
            readGraph(BitReader(inflated))
        } catch (error: StarMapShareCodeException) {
            throw error
        } catch (error: Exception) {
            throw StarMapShareCodeException("Map code is malformed: ${error.message ?: "invalid bitstream"}", error)
        }
    }

    /**
     * Inspects the raw decompressed payload bytes of an encoded HML v3 code (for verification/audits).
     */
    internal fun decodeRawPayloadBytes(code: String): ByteArray {
        val cleaned = code.replace(whitespaceRegex, "")
        val raw = if (cleaned.startsWith(PREFIX)) cleaned.removePrefix(PREFIX) else cleaned
        val framed = Base64.getUrlDecoder().decode(raw)
        if (framed.size <= HEAD_BYTES) throw StarMapShareCodeException("Map code is too short to be valid.")
        return inflateRaw(framed.copyOfRange(HEAD_BYTES, framed.size))
    }

    internal fun checksum16(buf: ByteArray): Int {
        var h = 0x811c9dc5u
        for (b in buf) {
            h = (h xor (b.toInt() and 0xFF).toUInt()) * 0x01000193u
        }
        return (h and 0xFFFFu).toInt()
    }

    internal fun indexBits(n: Int): Int = if (n <= 1) 1 else ceil(ln(n.toDouble()) / ln(2.0)).toInt()

    private fun trimLabel(label: String): String = if (label.length > MAX_LABEL_LENGTH) label.substring(0, MAX_LABEL_LENGTH) else label

    private fun finiteTs(ts: Long?): Long? = ts?.takeIf { it >= 0L }

    private fun checkNodeCount(graph: StarMapGraph) {
        if (graph.nodes.size > MAX_NODES) throw StarMapShareCodeException("节点超过 $MAX_NODES 个，无法生成布局码。")
    }

    private fun writeGraph(
        w: BitWriter,
        graph: StarMapGraph,
    ) {
        val dict = StringDict()
        for (node in graph.nodes) {
            dict.id(trimLabel(node.label))
            dict.id(node.category)
        }
        val stamps = graph.nodes.mapNotNull { finiteTs(it.timestamp) }
        val minTs = stamps.minOrNull() ?: 0L
        val maxTs = stamps.maxOrNull() ?: 0L
        val span = max(0L, maxTs - minTs)

        w.varint(minTs)
        w.varint(maxTs)
        w.varint(dict.list.size.toLong())
        for (s in dict.list) {
            w.str(s)
        }
        w.varint(graph.nodes.size.toLong())
        for (node in graph.nodes) {
            writeNode(w, node, dict, minTs, span)
        }

        val order = HashMap<String, Int>(graph.nodes.size)
        graph.nodes.forEachIndexed { idx, node -> order[node.id] = idx }
        // HML v3 omits dangling edges. Apply the reader's limit to the edges actually on the wire.
        val edgeCount = graph.edges.count { it.source in order && it.target in order }
        if (edgeCount > MAX_EDGES) throw StarMapShareCodeException("连线超过 $MAX_EDGES 条，无法生成布局码。")
        val bits = indexBits(graph.nodes.size)
        w.varint(edgeCount.toLong())
        for (edge in graph.edges) {
            val source = order[edge.source] ?: continue
            val target = order[edge.target] ?: continue
            w.uint(source, bits)
            w.uint(target, bits)
        }
    }

    private fun writeNode(
        w: BitWriter,
        node: StarMapNode,
        dict: StringDict,
        minTs: Long,
        span: Long,
    ) {
        w.uint(kinds.indexOf(node.kind).coerceAtLeast(0), 1)
        w.varint(dict.id(trimLabel(node.label)).toLong())
        w.varint(dict.id(node.category).toLong())
        w.varint(node.useCount.coerceAtLeast(0).toLong())
        w.uint(states.indexOf(node.state).coerceAtLeast(0), 2)
        val wireMemSource = if (node.kind == StarMapNodeKind.MEMORY) node.memorySource else StarMapMemorySource.NONE
        w.uint(memorySources.indexOf(wireMemSource).coerceAtLeast(0), 2)
        w.uint(createdBys.indexOf(node.createdBy).coerceAtLeast(0), 2)
        w.bit(node.pinned)

        val ts = finiteTs(node.timestamp)
        if (ts == null) {
            w.bit(false)
        } else {
            w.bit(true)
            val quantized =
                if (span > 0L) {
                    (((ts - minTs).toDouble() / span.toDouble()) * REC_MAX.toDouble())
                        .roundToInt()
                        .coerceIn(0, REC_MAX)
                } else {
                    0
                }
            w.uint(quantized, REC_BITS)
        }
    }

    private fun readGraph(r: BitReader): StarMapGraph {
        val minTs = r.varint()
        val maxTs = r.varint()
        val span = max(0L, maxTs - minTs)

        val dictLen = r.varintCount(MAX_DICT_ENTRIES, "dictionary")
        val dict = ArrayList<String>(dictLen)
        repeat(dictLen) {
            dict.add(r.str(MAX_STRING_BYTES))
        }

        val nodeCount = r.varintCount(MAX_NODES, "nodes")
        val nodes = ArrayList<StarMapNode>(nodeCount)
        for (i in 0 until nodeCount) {
            nodes.add(readNode(r, dict, i, minTs, span))
        }

        val bits = indexBits(nodeCount)
        val edgeCount = r.varintCount(MAX_EDGES, "edges")
        val edges = ArrayList<StarMapEdge>(edgeCount)
        repeat(edgeCount) {
            val srcIdx = r.uint(bits)
            val dstIdx = r.uint(bits)
            if (srcIdx in nodes.indices && dstIdx in nodes.indices) {
                edges.add(StarMapEdge(source = nodes[srcIdx].id, target = nodes[dstIdx].id))
            }
        }

        val clusters = rebuildStarMapClusters(nodes)
        val memoryCount = nodes.count { it.kind == StarMapNodeKind.MEMORY }
        val skillCount = nodes.size - memoryCount
        return StarMapGraph(
            nodes = nodes,
            edges = edges,
            clusters = clusters,
            memory = emptyList(),
            stats =
                StarMapStats(
                    nodes = nodes.size,
                    relatedEdges = edges.size,
                    categories = clusters.size,
                    memoryNodes = memoryCount,
                    learnedSkills = skillCount,
                    imported = true,
                ),
        )
    }

    private fun readNode(
        r: BitReader,
        dict: List<String>,
        index: Int,
        minTs: Long,
        span: Long,
    ): StarMapNode {
        val kind = kinds.getOrElse(r.uint(1)) { StarMapNodeKind.SKILL }
        val label = dict.getOrElse(r.varintCount(MAX_DICT_ENTRIES, "label index")) { "" }
        val category = dict.getOrElse(r.varintCount(MAX_DICT_ENTRIES, "category index")) { "" }
        val useCount = r.varint().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val state = states.getOrElse(r.uint(2)) { StarMapNodeState.ACTIVE }
        val memSrc = memorySources.getOrElse(r.uint(2)) { StarMapMemorySource.NONE }
        val createdBy = createdBys.getOrElse(r.uint(2)) { StarMapCreatedBy.NONE }
        val pinned = r.bit() == 1
        val hasTimestamp = r.bit() == 1
        val timestamp =
            if (hasTimestamp) {
                val q = r.uint(REC_BITS)
                minTs + if (span > 0L) Math.round((q.toDouble() / REC_MAX.toDouble()) * span.toDouble()) else 0L
            } else {
                null
            }

        val isMemory = kind == StarMapNodeKind.MEMORY
        val resolvedMemSrc =
            if (isMemory) {
                if (memSrc == StarMapMemorySource.NONE) StarMapMemorySource.MEMORY else memSrc
            } else {
                StarMapMemorySource.NONE
            }
        val synthesizedId = if (isMemory) "memory:${resolvedMemSrc.wireValue}:$index" else "s$index"

        return StarMapNode(
            id = synthesizedId,
            label = label,
            kind = kind,
            category = category,
            timestamp = timestamp,
            useCount = useCount,
            state = state,
            createdBy = createdBy,
            memorySource = resolvedMemSrc,
            pinned = pinned,
        )
    }

    private fun deflateRaw(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(max(32, input.size / 2))
            val buffer = ByteArray(4096)
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count > 0) {
                    out.write(buffer, 0, count)
                } else if (deflater.needsInput()) {
                    break
                }
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflateRaw(input: ByteArray): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(max(64, input.size * 2))
            val buffer = ByteArray(4096)
            var total = 0
            while (!inflater.finished()) {
                val count =
                    try {
                        inflater.inflate(buffer)
                    } catch (error: DataFormatException) {
                        throw StarMapShareCodeException("Invalid compressed stream", error)
                    }
                if (count > 0) {
                    total += count
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw StarMapShareCodeException("Map code exceeds maximum allowed size.")
                    }
                    out.write(buffer, 0, count)
                } else {
                    if (inflater.needsDictionary()) {
                        throw StarMapShareCodeException("Unexpected dictionary in compressed stream.")
                    }
                    if (inflater.needsInput()) {
                        if (!inflater.finished()) {
                            throw StarMapShareCodeException("Truncated compressed stream.")
                        }
                        break
                    }
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private class StringDict {
        private val index = HashMap<String, Int>()
        val list = ArrayList<String>()

        fun id(s: String): Int =
            index.getOrPut(s) {
                val next = list.size
                if (next >= MAX_DICT_ENTRIES) throw StarMapShareCodeException("布局码中的不同文本超过 $MAX_DICT_ENTRIES 项。")
                list.add(s)
                next
            }
    }

    internal class BitWriter {
        private var bytes = ByteArray(32)
        private var position = 0

        private fun reserve(bits: Int) {
            if (bits > MAX_DECOMPRESSED_BYTES * 8 - position) {
                throw StarMapShareCodeException("布局数据超过 2 MiB，无法生成布局码。")
            }
            val required = (position + bits + 7) ushr 3
            if (required > bytes.size) bytes = bytes.copyOf(max(required, (bytes.size * 2).coerceAtMost(MAX_DECOMPRESSED_BYTES)))
        }

        fun bit(value: Boolean) {
            uint(if (value) 1 else 0, 1)
        }

        fun uint(
            value: Int,
            width: Int,
        ) {
            reserve(width)
            var remaining = width
            var v = value
            while (remaining > 0) {
                val index = position ushr 3
                val offset = position and 7
                val count = minOf(remaining, 8 - offset)
                val chunk = v and ((1 shl count) - 1)
                bytes[index] = (bytes[index].toInt() or (chunk shl offset)).toByte()
                position += count
                remaining -= count
                v = v ushr count
            }
        }

        // Matches loadout.ts exactly: 1 continuation bit FIRST, followed by 7 payload bits LSB-first.
        fun varint(value: Long) {
            var v = value.coerceAtLeast(0L)
            do {
                val group = (v and 0x7FL).toInt()
                v = v ushr 7
                uint((group shl 1) or (if (v > 0L) 1 else 0), 8)
            } while (v > 0L)
        }

        fun str(s: String) {
            if (s.length > MAX_STRING_BYTES) throw StarMapShareCodeException("单条布局文本超过 $MAX_STRING_BYTES 字节。")
            val encoded = s.toByteArray(Charsets.UTF_8)
            if (encoded.size > MAX_STRING_BYTES) throw StarMapShareCodeException("单条布局文本超过 $MAX_STRING_BYTES 字节。")
            varint(encoded.size.toLong())
            if ((position and 7) == 0) {
                reserve(encoded.size * 8)
                encoded.copyInto(bytes, position ushr 3)
                position += encoded.size * 8
            } else {
                for (b in encoded) uint(b.toInt(), 8)
            }
        }

        fun toByteArray(): ByteArray = bytes.copyOf((position + 7) ushr 3)
    }

    internal class BitReader(
        private val buf: ByteArray,
    ) {
        private var pos = 0

        fun bit(): Int {
            if (pos >= buf.size * 8) {
                throw StarMapShareCodeException("loadout truncated")
            }
            val i = pos++
            return (buf[i ushr 3].toInt() ushr (i and 7)) and 1
        }

        fun uint(width: Int): Int {
            var v = 0
            for (i in 0 until width) {
                v = v or (bit() shl i)
            }
            return v
        }

        fun varint(): Long {
            var v = 0L
            var shift = 0
            while (true) {
                if (shift > 56) throw StarMapShareCodeException("varint overflow")
                val cont = bit()
                v += uint(7).toLong() shl shift
                shift += 7
                if (cont == 0) return v
            }
        }

        fun varintCount(
            maxAllowed: Int,
            label: String,
        ): Int {
            val raw = varint()
            if (raw < 0L || raw > maxAllowed.toLong()) {
                throw StarMapShareCodeException("Invalid $label count")
            }
            return raw.toInt()
        }

        fun str(maxBytes: Int): String {
            val len = varintCount(maxBytes, "string")
            val bytes = ByteArray(len)
            for (i in 0 until len) {
                bytes[i] = uint(8).toByte()
            }
            return bytes.toString(Charsets.UTF_8)
        }
    }
}
