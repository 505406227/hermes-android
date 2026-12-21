package app.hermes.android

import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

private val utf8Bom = "\ufeff".encodeToByteArray()

/** The only text changes made by native write_file are preserving a prior
 * UTF-8 BOM and, independently, converting CRLF, CR and LF to CRLF.
 * The public tool result contains bytes_written but no content hash. */
private class WriteHashes(
    addBom: Boolean,
) {
    private val plain = MessageDigest.getInstance("SHA-256")
    private val prefixed = if (addBom) MessageDigest.getInstance("SHA-256").apply { update(utf8Bom) } else null
    private var length = 0L

    fun update(bytes: ByteArray) {
        plain.update(bytes)
        prefixed?.update(bytes)
        length += bytes.size
    }

    fun finish() =
        buildList {
            add(length to plain.digest().toByteString().hex())
            prefixed?.let { add(length + utf8Bom.size to it.digest().toByteString().hex()) }
        }
}

/** Keep only fixed-size evidence across a page boundary or expansion of a
 * truncated receipt. Discard text before returning to the history mapper. */
@ConsistentCopyVisibility
data class HistoryWriteProof private constructor(
    internal val row: Long,
    private val candidates: List<Pair<Long, String>>,
) {
    internal val original get() = candidates.firstOrNull()?.second

    internal fun forSize(size: Long): String? {
        val matching = candidates.filter { it.first == size }.map { it.second }.distinct()
        if (matching.isEmpty()) return null
        if (matching.singleOrNull() == original) return original
        // Adding a BOM or converting three lone newlines both add three bytes.
        // Keep both exact possibilities until the first verified download pins one.
        return "v2:$original:" + matching.joinToString(":")
    }

    companion object {
        internal fun compute(
            row: Long,
            text: String,
        ): HistoryWriteProof {
            val addBom = !text.startsWith('\ufeff')
            val original = WriteHashes(addBom)
            val windows = if ('\n' in text || '\r' in text) WriteHashes(addBom) else null
            var start = 0
            while (start < text.length) {
                var end = start + minOf(8192, text.length - start)
                // Never split a Unicode scalar or a CRLF pair between chunks.
                if (end < text.length && (text[end - 1].isHighSurrogate() || text[end - 1] == '\r' && text[end] == '\n')) end--
                val chunk = text.substring(start, end)
                val raw =
                    try {
                        chunk.encodeToByteArray(throwOnInvalidSequence = true)
                    } catch (_: CharacterCodingException) {
                        return HistoryWriteProof(row, emptyList())
                    }
                original.update(raw)
                if (windows != null) {
                    val normalized = chunk.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
                    windows.update(if (normalized == chunk) raw else normalized.encodeToByteArray())
                }
                start = end
            }
            return HistoryWriteProof(row, original.finish() + windows?.finish().orEmpty())
        }
    }
}

private val sha256Hex = Regex("[0-9a-f]{64}")

/** Legacy values are the actual digest. For a transformed write the first
 * digest is an upgrade key only, never an additional accepted fingerprint. */
internal fun String.writeFingerprints(): List<String>? {
    if (sha256Hex.matches(this)) return listOf(this)
    if (!startsWith("v2:")) return null
    val hashes = removePrefix("v2:").split(':', limit = 4)
    if (hashes.size !in 2..3 || hashes.any { !sha256Hex.matches(it) } || hashes.distinct().size != hashes.size) return null
    return hashes.drop(1)
}

internal fun String?.upgradesWriteDigest(previous: String?): Boolean =
    this != null && (previous == null || sha256Hex.matches(previous) && startsWith("v2:$previous:"))

/** Only a complete visible assistant row can contribute a fingerprint.
 * A tool result, cached preview or model-written URL cannot supply one.
 * The fingerprint restricts a later download. It never authorizes a path. */
internal fun JSONObject.historyWriteProofs(row: Long?): Map<String, HistoryWriteProof> {
    if (row == null || row <= 0L) return emptyMap()
    val calls = optJSONArray("tool_calls") ?: return emptyMap()
    val seen = mutableSetOf<String>()
    return buildMap {
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            val id = call.clean("id").ifBlank { call.clean("call_id") }
            if (id.isBlank() || id.length > 256) continue
            if (!seen.add(id)) {
                remove(id)
                continue
            }
            val function = call.optJSONObject("function") ?: call
            if (function.opt("name") != "write_file" ||
                call.opt("truncated") == true ||
                function.opt("truncated") == true
            ) {
                continue
            }
            val args =
                when (val raw = function.toolArguments()) {
                    is JSONObject -> raw
                    is String ->
                        runCatching {
                            StrictJsonReader(raw, maxDepth = 8, maxKeys = 32, maxItems = 128).read() as? JSONObject
                        }.getOrNull()
                    else -> null
                } ?: continue
            val path = args.opt("path") as? String ?: continue
            val text = args.opt("content") as? String ?: continue
            if (path.isBlank() ||
                text.isEmpty() ||
                (args.has("device") && args.opt("device") != "server") ||
                (args.has("cross_profile") && args.opt("cross_profile") != false)
            ) {
                continue
            }
            put(id, HistoryWriteProof.compute(row, text))
        }
    }
}
