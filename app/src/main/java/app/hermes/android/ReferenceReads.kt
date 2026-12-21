package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

private fun JSONObject.successfulFrame() = !has("error") && (!has("is_error") || opt("is_error") == false)

private fun JSONObject.matchesSearch() =
    opt("name") == "session_search" &&
        (!has("tool_name") || opt("tool_name") == "session_search") &&
        (!has("tool_call_id") || opt("tool_call_id") == opt("tool_id")) &&
        successfulFrame()

/** One instance per NativeTurnStream, after session, replay epoch, admission and generation checks. */
internal class ReferenceReads(
    val selection: ReferenceSelection,
    val legacyInputFormat: Boolean = false,
) {
    private val started = mutableMapOf<String, String>()
    var read by mutableStateOf(emptySet<String>())
        private set

    fun start(payload: JSONObject) {
        val tool = payload.nativeText("tool_id").takeIf(String::isNotBlank) ?: return
        started.remove(tool)
        if (!payload.matchesSearch()) return
        val id = source(payload.optJSONObject("args") ?: return) ?: return
        if (selection.items.any { it.excerpt == null && it.id == id }) started[tool] = id
    }

    fun complete(payload: JSONObject) {
        val id = started.remove(payload.nativeText("tool_id")) ?: return
        if (!payload.matchesSearch()) return
        if (payload.has("args") && source(payload.optJSONObject("args") ?: return) != id) return
        val result = nativeToolObject(payload.opt("result")) ?: return
        if (result.opt("success") != true || !result.successfulFrame()) return
        if (result.opt("session_id") != id || !result.matchesLink(id)) return
        val proved =
            when (result.nativeText("mode")) {
                "read", "scroll" -> result.hasContent()
                "discover" -> {
                    val rows = result.optJSONArray("results") ?: return
                    (0 until rows.length()).any { index ->
                        val hit = rows.optJSONObject(index) ?: return@any false
                        hit.opt("session_id") == id && hit.successfulFrame() && hit.matchesLink(id) && hit.hasContent()
                    }
                }
                else -> false
            }
        if (proved) read = read + id
    }

    private fun source(args: JSONObject): String? {
        val profile = selection.target.profile
        if (args.has("profile") && args.opt("profile") != profile) return null
        return args.nativeText("session_id").removePrefix("$profile/").takeIf { it.isNotBlank() && '/' !in it }
    }

    private fun JSONObject.matchesLink(id: String): Boolean {
        if (has("profile") && opt("profile") != selection.target.profile) return false
        return !has("link") || opt("link") == "@session:$id" || opt("link") == "@session:${selection.target.profile}/$id"
    }

    private fun JSONObject.hasContent(): Boolean {
        val rows = optJSONArray("messages") ?: return false
        return (0 until rows.length()).any { index ->
            val row = rows.optJSONObject(index) ?: return@any false
            (row.opt("role") == "user" || row.opt("role") == "assistant") && row.nativeText("content").isNotBlank()
        }
    }
}
