package app.hermes.android

import android.content.Context
import androidx.annotation.StringRes
import org.json.JSONObject

private val mcpQualifiedName = Regex("""mcp__([a-zA-Z0-9_.-]{1,96}?)__([a-zA-Z0-9_.-]{1,128})""")

/** Describe what a tool requested. Neither a matching name nor a successful call proves an effect on the device. */
internal fun Part.Tool.mcpLabel(
    context: Context,
    locale: HermesLocale,
): String? {
    if (!name.startsWith("mcp__")) return null
    val localized = context.forHermesLocale(locale).resources
    val (source, tool) =
        mcpQualifiedName.matchEntire(name)?.destructured
            ?: return localized.getString(R.string.parity_tool_mcp)
    val actionRes =
        when (tool) {
            "phone_observe" -> R.string.parity_tool_observe
            "phone_act" -> phoneActionRes(preview)
            "phone_finish" -> R.string.parity_tool_finish
            else -> null
        }
    val action = if (actionRes == null) locale.isolateTitle(tool) else localized.getString(actionRes)
    return localized.getString(R.string.parity_tool_mcp_source, action, source)
}

@StringRes
private fun phoneActionRes(preview: String): Int {
    if (preview.isBlank() || preview.length > 8192) return R.string.parity_mobile_op_generic
    val action =
        try {
            val root = StrictJsonReader(preview, maxDepth = 5, maxKeys = 24, maxItems = 24).read() as? JSONObject
            root?.opt("action") as? String
        } catch (_: Exception) {
            // Native history may omit or truncate arguments. Do not infer an action from fragments or output.
            null
        }
    return when (action) {
        "scroll_forward" -> R.string.parity_tool_scroll
        "click" -> R.string.parity_tool_tap
        "insert_text" -> R.string.parity_tool_insert
        else -> R.string.parity_mobile_op_generic
    }
}
