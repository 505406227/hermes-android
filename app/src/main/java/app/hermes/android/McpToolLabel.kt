package app.hermes.android

import org.json.JSONObject

private val mcpQualifiedName = Regex("""mcp__([a-zA-Z0-9_.-]{1,96}?)__([a-zA-Z0-9_.-]{1,128})""")

/** Describe what a tool requested. Neither a matching name nor a successful call proves an effect on the device. */
internal fun Part.Tool.mcpLabel(): String? {
    if (!name.startsWith("mcp__")) return null
    val (source, tool) = mcpQualifiedName.matchEntire(name)?.destructured ?: return "MCP 工具"
    val action =
        when (tool) {
            "phone_observe" -> "观察页面"
            "phone_act" -> phoneActionLabel(preview)
            "phone_finish" -> "结束协助"
            else -> tool
        }
    return "$action · $source"
}

private fun phoneActionLabel(preview: String): String {
    if (preview.isBlank() || preview.length > 8192) return "手机操作"
    val action =
        try {
            val root = StrictJsonReader(preview, maxDepth = 5, maxKeys = 24, maxItems = 24).read() as? JSONObject
            root?.opt("action") as? String
        } catch (_: Exception) {
            // Native history may omit or truncate arguments. Do not infer an action from fragments or output.
            null
        }
    return when (action) {
        "scroll_forward" -> "滚动页面"
        "click" -> "点按控件"
        "insert_text" -> "填入文字"
        else -> "手机操作"
    }
}
