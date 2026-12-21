package app.hermes.android

import org.json.JSONObject

/** Only a complete visible assistant row can contribute a fingerprint.
 * A tool result, cached preview or model-written URL cannot supply one.
 * The fingerprint restricts a later download. It never authorizes a path. */
internal fun JSONObject.historyWriteProofs(row: Long?): Map<String, Pair<Long, String>> {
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
            put(id, row to phoneTextDigest(text))
        }
    }
}
