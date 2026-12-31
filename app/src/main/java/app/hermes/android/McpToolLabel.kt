package app.hermes.android

import org.json.JSONObject

private val mcpQualifiedName = Regex("""mcp__([a-zA-Z0-9_.-]{1,96}?)__([a-zA-Z0-9_.-]{1,128})""")

/** Describe what a tool requested. Neither a matching name nor a successful call proves an effect on the device. */
internal fun Part.Tool.mcpLabel(locale: HermesLocale): String? {
    if (!name.startsWith("mcp__")) return null
    val (source, tool) = mcpQualifiedName.matchEntire(name)?.destructured ?: return AppStrings.resolve(locale, AppStringKey.TOOL_MCP)
    val key =
        when (tool) {
            "phone_observe" -> AppStringKey.TOOL_OBSERVE
            "phone_act" -> phoneActionKey(preview)
            "phone_finish" -> AppStringKey.TOOL_FINISH
            else -> null
        }
    val action = if (key == null) locale.isolateTitle(tool) else AppStrings.resolve(locale, key)
    return AppStrings.resolve(locale, AppStringKey.TOOL_MCP_SOURCE, action, source)
}

private fun phoneActionKey(preview: String): AppStringKey {
    if (preview.isBlank() || preview.length > 8192) return AppStringKey.MOBILE_OP_GENERIC
    val action =
        try {
            val root = StrictJsonReader(preview, maxDepth = 5, maxKeys = 24, maxItems = 24).read() as? JSONObject
            root?.opt("action") as? String
        } catch (_: Exception) {
            // Native history may omit or truncate arguments. Do not infer an action from fragments or output.
            null
        }
    return when (action) {
        "scroll_forward" -> AppStringKey.TOOL_SCROLL
        "click" -> AppStringKey.TOOL_TAP
        "insert_text" -> AppStringKey.TOOL_INSERT
        else -> AppStringKey.MOBILE_OP_GENERIC
    }
}
